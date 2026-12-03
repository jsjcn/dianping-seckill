package com.hmdp.support.knowledge;

import com.hmdp.support.auth.Actor;
import com.hmdp.support.common.*;
import com.hmdp.support.policy.*;
import com.hmdp.support.retrieval.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import static com.hmdp.support.knowledge.KnowledgeDocument.Status.*;

@Service
public class KnowledgeService {
    public record Draft(String shopId, String voucherId, String topic, String title, String content,
                        PolicyRules rules, Instant validFrom, Instant validTo,
                        KnowledgeDocument.SourceKind sourceKind, String sourceUri) {}
    private final KnowledgeRepository repository;
    private final EmbeddingGateway model;
    private final KnowledgeIndexWorker worker;
    private final PolicyEngine policy;
    private final Json json;
    private final Clock clock;
    private final TransactionTemplate transaction;
    public KnowledgeService(KnowledgeRepository repository, EmbeddingGateway model, KnowledgeIndexWorker worker,
                            PolicyEngine policy, Json json, Clock clock, PlatformTransactionManager manager) {
        this.repository=repository; this.model=model; this.worker=worker; this.policy=policy;
        this.json=json; this.clock=clock; this.transaction=new TransactionTemplate(manager);
    }
    public KnowledgeDocument createDraft(Actor actor, Draft request) {
        actor.requireEditor(request.shopId()); validate(request);
        String key=request.shopId()+"|"+Objects.toString(request.voucherId(),"*")+"|"+request.topic();
        repository.ensurePolicyLock(key);
        return transaction.execute(status -> {
            repository.lockPolicy(key);
            String rules=json.write(request.rules());
            var doc=new KnowledgeDocument(UUID.randomUUID().toString(),key,repository.nextVersion(key),request.shopId(),
                request.voucherId(),request.topic(),request.title(),request.content(),rules,request.validFrom(),request.validTo(),
                DRAFT,request.sourceKind(),request.sourceUri(),actor.userId(),null,sha256(request.content()+"\n"+rules),0,clock.instant());
            repository.insert(doc);
            repository.audit(actor.userId(),"KNOWLEDGE_DRAFT",doc.id(),Map.of("checksum",doc.checksum()),clock.instant());
            return doc;
        });
    }
    public KnowledgeDocument submit(Actor actor, String id, long expected) {
        var doc=require(id); actor.requireEditor(doc.shopId());
        transaction.executeWithoutResult(status -> {
            if (repository.transition(id,expected,DRAFT,IN_REVIEW,null)!=1) throw stale();
            repository.audit(actor.userId(),"KNOWLEDGE_SUBMIT",id,Map.of("expectedVersion",expected),clock.instant());
        });
        return require(id);
    }
    public KnowledgeDocument publish(Actor reviewer, String id, long expected, String supersedesId) {
        var candidate=require(id); reviewer.requireReviewer(candidate.shopId());
        if (candidate.authorId().equals(reviewer.userId())) throw new SupportException("SELF_REVIEW_DENIED","规则作者不能审核自己的发布",403);
        if (candidate.status()!=IN_REVIEW || candidate.stateVersion()!=expected) throw stale();
        // Expensive model calls deliberately run outside database transactions/locks.
        List<KnowledgeChunk> prepared=new ArrayList<>();
        var chunks=model.chunks(candidate.content()); String identity=null;
        for (int offset=0; offset<chunks.size(); offset+=32) {
            var part=chunks.subList(offset,Math.min(offset+32,chunks.size()));
            var vectors=model.embed(part.stream().map(EmbeddingGateway.Chunk::text).toList(),EmbeddingGateway.InputType.DOCUMENT);
            if (identity!=null && !identity.equals(vectors.identity())) throw SupportException.unavailable("MODEL_CHANGED_DURING_INDEX","模型版本在索引期间发生变化，请重试");
            identity=vectors.identity();
            for (int i=0;i<part.size();i++) {
                var chunk=part.get(i);
                prepared.add(new KnowledgeChunk(id+":"+chunk.index(),id,chunk.index(),chunk.startChar(),chunk.endChar(),
                    chunk.text(),vectors.vectors().get(i),vectors.identity()));
            }
        }
        transaction.executeWithoutResult(status -> {
            repository.lockPolicy(candidate.policyKey());
            var current=require(id);
            if (current.status()!=IN_REVIEW || current.stateVersion()!=expected || !current.checksum().equals(candidate.checksum())) throw stale();
            var overlaps=repository.overlapping(candidate);
            if (!overlaps.isEmpty()) {
                if (overlaps.size()!=1 || !overlaps.getFirst().id().equals(supersedesId)
                    || !candidate.validFrom().isAfter(overlaps.getFirst().validFrom()))
                    throw SupportException.conflict("POLICY_VALIDITY_CONFLICT","同一适用范围内存在有效期重叠的政策，请指定替代版本并修正时间");
                repository.closeValidity(supersedesId,candidate.validFrom());
                repository.audit(reviewer.userId(),"KNOWLEDGE_SUPERSEDE",supersedesId,Map.of("replacement",id),clock.instant());
            } else if (supersedesId!=null) throw SupportException.conflict("SUPERSEDED_VERSION_MISMATCH","指定的旧版本与当前适用政策不匹配");
            repository.insertChunks(prepared);
            if (repository.transition(id,expected,IN_REVIEW,PUBLISHED,reviewer.userId())!=1) throw stale();
            repository.enqueueIndex(id,clock.instant());
            repository.audit(reviewer.userId(),"KNOWLEDGE_PUBLISH",id,Map.of("checksum",candidate.checksum(),"chunks",prepared.size()),clock.instant());
        });
        // Durable outbox retries any failure after commit. Current DB scope is checked at query time.
        worker.synchronize(id);
        return require(id);
    }
    public KnowledgeDocument withdraw(Actor reviewer,String id,long expected,String reason) {
        var doc=require(id); reviewer.requireReviewer(doc.shopId());
        if (reason==null || reason.isBlank() || reason.length()>1000) throw new IllegalArgumentException("Withdrawal reason required");
        transaction.executeWithoutResult(status -> {
            repository.lockPolicy(doc.policyKey());
            if (repository.transition(id,expected,PUBLISHED,WITHDRAWN,reviewer.userId())!=1) throw stale();
            repository.enqueueIndex(id,clock.instant());
            repository.audit(reviewer.userId(),"KNOWLEDGE_WITHDRAW",id,Map.of("reason",reason),clock.instant());
        });
        worker.synchronize(id); return require(id);
    }
    public KnowledgeDocument require(String id) {
        return repository.find(id).orElseThrow(() -> new SupportException("KNOWLEDGE_NOT_FOUND","未找到知识文档",404));
    }
    private void validate(Draft value) {
        if (value.shopId()==null || !value.shopId().matches("[0-9]{1,20}|PLATFORM")
            || (value.voucherId()!=null && !value.voucherId().matches("[0-9]{1,20}"))
            || (value.shopId().equals("PLATFORM") && value.voucherId()!=null)
            || value.topic()==null || !value.topic().matches("[A-Z][A-Z_]{1,40}")
            || value.title()==null || value.title().isBlank() || value.title().length()>300
            || value.content()==null || value.content().isBlank() || value.content().length()>100000
            || value.validFrom()==null || (value.validTo()!=null && !value.validTo().isAfter(value.validFrom()))
            || value.sourceKind()==null || value.sourceUri()==null || value.sourceUri().length()>1000
            || !value.sourceUri().matches("(?s)(https://|http://|project:|demo:).+")) throw new IllegalArgumentException("Invalid draft");
        if (value.topic().equals("COUPON_POLICY") && value.voucherId()==null) throw new IllegalArgumentException("Coupon policy requires voucher identity");
        if (value.sourceKind()==KnowledgeDocument.SourceKind.PUBLIC_DATASET)
            throw new IllegalArgumentException("Public evaluation datasets cannot become merchant knowledge");
        policy.validate(value.rules());
    }
    private static SupportException stale() { return SupportException.conflict("KNOWLEDGE_STATE_CHANGED","文档状态已改变，请刷新后重试"); }
    private static String sha256(String input) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
