package com.hmdp.support.retrieval;

import com.hmdp.support.common.SupportException;
import com.hmdp.support.observability.ExecutionTrace;
import static com.hmdp.support.observability.ExecutionTrace.*;
import com.hmdp.support.knowledge.*;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class RetrievalService {
    /** The business adapter resolves purchasedPolicyId and policyAsOf from the authenticated order. */
    public record Scope(String shopId, String voucherId, Instant policyAsOf, String purchasedPolicyId) {
        public Scope { Objects.requireNonNull(shopId); Objects.requireNonNull(policyAsOf); }
    }
    public enum Mode { FULL, HYBRID_NO_RERANK, LEXICAL_ONLY }
    public record Evidence(String documentId, String title, int version, String shopId, String voucherId,
                           String sourceKind, String sourceUri, String checksum, Instant validFrom,
                           Instant validTo, String fullContent, String rulesJson, List<String> matchedChunkIds) {}
    public record Result(String route, List<Evidence> evidence, List<String> degradedReasons,
                         List<SearchIndex.Hit> candidates, boolean completePolicyDocumentFound) {}
    private final KnowledgeRepository repository;
    private final SearchIndex index;
    private final EmbeddingGateway model;
    public RetrievalService(KnowledgeRepository repository, SearchIndex index, EmbeddingGateway model) {
        this.repository=repository; this.index=index; this.model=model;
    }
    public Result retrieve(String query, Scope scope, boolean exactPolicy, Mode mode) {
        long started=System.nanoTime();
        try {
            Result result=retrieveChecked(query,scope,exactPolicy,mode);
            emit(Event.RETRIEVAL,result.degradedReasons().isEmpty()?Code.valueOf(result.route()):Code.DEGRADED,
                (System.nanoTime()-started)/1_000_000,-1,-1,result.evidence().size()); return result;
        } catch(RuntimeException failure) {
            emit(Event.RETRIEVAL,ExecutionTrace.failure(failure),(System.nanoTime()-started)/1_000_000,-1,-1,0); throw failure;
        }
    }
    private Result retrieveChecked(String query, Scope scope, boolean exactPolicy, Mode mode) {
        if (query == null || query.isBlank() || query.length() > 2000) throw new IllegalArgumentException("Query required");
        var docs = repository.eligible(scope.shopId(), scope.voucherId(), scope.policyAsOf());
        if (scope.purchasedPolicyId() != null) {
            var purchased = repository.find(scope.purchasedPolicyId()).orElseThrow(() -> SupportException.conflict("PURCHASE_POLICY_MISSING", "购买时的规则记录缺失，需要人工核实"));
            if (!purchased.shopId().equals(scope.shopId()) || !Objects.equals(purchased.voucherId(), scope.voucherId())) throw SupportException.forbidden();
            if (!purchased.appliesAt(scope.policyAsOf())) throw SupportException.conflict("PURCHASE_POLICY_INVALID", "购买时政策已失效或被撤回，需要人工核实");
            docs = new ArrayList<>(docs);
            docs.removeIf(doc -> doc.policyKey().equals(purchased.policyKey()));
            docs.add(purchased);
        }
        // Known coupon identity takes a deterministic path to full policy, including exceptions.
        if (exactPolicy && scope.voucherId() != null) {
            var policies = docs.stream().filter(doc -> doc.topic().equals("COUPON_POLICY")
                && doc.shopId().equals(scope.shopId()) && Objects.equals(doc.voucherId(), scope.voucherId())).toList();
            if (policies.size() > 1) throw SupportException.conflict("POLICY_CONFLICT", "发现适用规则冲突，需要人工核实");
            return new Result("EXACT_POLICY", policies.stream().map(doc -> evidence(doc,List.of())).toList(), List.of(), List.of(), policies.size()==1);
        }
        var allowed = docs.stream().collect(Collectors.toMap(KnowledgeDocument::id, Function.identity()));
        if (allowed.isEmpty()) return new Result("NO_APPLICABLE_KNOWLEDGE", List.of(), List.of(), List.of(), false);
        List<String> degraded = new ArrayList<>();
        EmbeddingGateway.Embeddings queryEmbedding = null;
        if (mode != Mode.LEXICAL_ONLY) {
            try { queryEmbedding=model.embed(List.of(query), EmbeddingGateway.InputType.QUERY); }
            catch (SupportException error) { degraded.add(error.code()); }
        }
        var hits = index.search(query, queryEmbedding==null ? null : queryEmbedding.vectors().getFirst(),
            queryEmbedding==null ? null : queryEmbedding.identity(), allowed.keySet(), 20);
        if (mode == Mode.FULL && !hits.isEmpty()) {
            try {
                var ranking = model.rerank(query, hits.stream().map(SearchIndex.Hit::text).toList());
                var original = hits;
                hits = ranking.stream().map(item -> original.get(item.index())).toList();
                if (ranking.stream().anyMatch(EmbeddingGateway.Ranked::truncated)) degraded.add("RERANK_EXCERPT_TRUNCATED_PARENT_PRESERVED");
            } catch (SupportException error) { degraded.add("RERANK_" + error.code()); }
        }
        // Final authoritative check protects against withdrawal/publication during remote calls.
        var stillAllowed = repository.eligible(scope.shopId(), scope.voucherId(), scope.policyAsOf()).stream()
            .collect(Collectors.toMap(KnowledgeDocument::id, Function.identity()));
        Map<String, List<String>> parents = new LinkedHashMap<>();
        for (var hit : hits) if (stillAllowed.containsKey(hit.documentId()))
            parents.computeIfAbsent(hit.documentId(), ignored -> new ArrayList<>()).add(hit.chunkId());
        List<Evidence> evidence = parents.entrySet().stream().limit(5)
            .map(entry -> evidence(stillAllowed.get(entry.getKey()), entry.getValue())).toList();
        return new Result(queryEmbedding==null ? "LEXICAL" : "HYBRID", evidence, List.copyOf(degraded), hits, false);
    }
    private static Evidence evidence(KnowledgeDocument doc, List<String> chunks) {
        return new Evidence(doc.id(),doc.title(),doc.version(),doc.shopId(),doc.voucherId(),doc.sourceKind().name(),
            doc.sourceUri(),doc.checksum(),doc.validFrom(),doc.validTo(),doc.content(),doc.rulesJson(),List.copyOf(chunks));
    }
}
