package com.hmdp.support.knowledge;

import com.hmdp.support.auth.Actor;
import com.hmdp.support.common.SupportException;
import com.hmdp.support.policy.PolicyRules;
import com.hmdp.support.retrieval.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.NONE,
    properties={"support.index-path=./target/knowledge-integration-index","support.index-retry-ms=600000"})
@ActiveProfiles("test")
class KnowledgeRetrievalTest {
    @Autowired KnowledgeService knowledge;
    @Autowired KnowledgeRepository repository;
    @Autowired RetrievalService retrieval;
    @Autowired KnowledgeIndexWorker worker;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean EmbeddingGateway model;
    @MockitoSpyBean LuceneSearchIndex index;
    private static final Instant START=Instant.parse("2026-01-01T00:00:00Z"), NOW=Instant.parse("2026-11-04T00:00:00Z");
    private static final Actor EDITOR=new Actor("editor",Actor.Role.KNOWLEDGE_EDITOR,Set.of("1","2","PLATFORM"));
    private static final Actor REVIEWER=new Actor("reviewer",Actor.Role.KNOWLEDGE_REVIEWER,Set.of("1","2","PLATFORM"));
    @BeforeEach void prepare() {
        for (String table : List.of("knowledge_index_event","knowledge_chunk","knowledge_document","knowledge_policy_lock","support_audit")) jdbc.update("DELETE FROM "+table);
        when(model.chunks(anyString())).thenAnswer(call -> { String text=call.getArgument(0); return List.of(new EmbeddingGateway.Chunk(0,0,text.length(),text)); });
        when(model.embed(anyList(),any())).thenAnswer(call -> {
            List<String> inputs=call.getArgument(0);
            return new EmbeddingGateway.Embeddings("test-real-index-fake-model-v1",inputs.stream().map(text -> { float[] vector=new float[512]; vector[0]=1; return vector; }).toList());
        });
        when(model.rerank(anyString(),anyList())).thenAnswer(call -> {
            List<String> docs=call.getArgument(1); List<EmbeddingGateway.Ranked> result=new ArrayList<>();
            for(int i=0;i<docs.size();i++) result.add(new EmbeddingGateway.Ranked(i,docs.size()-i,false));
            return result;
        });
    }
    private KnowledgeService.Draft draft(String shop,String voucher,String topic,String text,Instant from) {
        var rules=new PolicyRules(false,new PolicyRules.Expr(PolicyRules.Op.ALL,null,null,List.of()),List.of());
        return new KnowledgeService.Draft(shop,voucher,topic,"测试预约政策",text,rules,from,null,
            KnowledgeDocument.SourceKind.SYNTHETIC_DEMO,"demo:test-only");
    }
    private KnowledgeDocument publish(String shop,String voucher,String topic,String text) {
        var doc=knowledge.createDraft(EDITOR,draft(shop,voucher,topic,text,START));
        doc=knowledge.submit(EDITOR,doc.id(),doc.stateVersion());
        return knowledge.publish(REVIEWER,doc.id(),doc.stateVersion(),null);
    }
    private RetrievalService.Scope scope(String shop,String voucher,Instant time) { return new RetrievalService.Scope(shop,voucher,time,null); }
    @Test void reviewedPublicationPersistsChunksAndSearchableSource() {
        var doc=publish("1","10","RESERVATION","请提前一天电话预约。法定节假日除外。");
        assertThat(doc.stateVersion()).isEqualTo(2);
        assertThat(repository.chunks(doc.id())).hasSize(1);
        var result=retrieval.retrieve("需要预约吗",scope("1","10",NOW),false,RetrievalService.Mode.FULL);
        assertThat(result.evidence()).singleElement().satisfies(e -> {
            assertThat(e.documentId()).isEqualTo(doc.id());
            assertThat(e.fullContent()).contains("法定节假日除外");
            assertThat(e.sourceKind()).isEqualTo("SYNTHETIC_DEMO");
        });
    }
    @Test void customerAndWrongMerchantCannotAuthorKnowledge() {
        assertThatThrownBy(() -> knowledge.createDraft(new Actor("user",Actor.Role.CUSTOMER,Set.of("1")),draft("1","10","GENERAL","规则",START))).isInstanceOf(SupportException.class);
        assertThatThrownBy(() -> knowledge.createDraft(new Actor("editor-other",Actor.Role.KNOWLEDGE_EDITOR,Set.of("2")),draft("1","10","GENERAL","规则",START))).isInstanceOf(SupportException.class);
    }
    @Test void publicEvaluationResponsesCannotBecomePublishedMerchantFacts() {
        var source=draft("1","10","COUPON_POLICY","公开语料中的模拟回复",START);
        var request=new KnowledgeService.Draft(source.shopId(),source.voucherId(),source.topic(),source.title(),source.content(),
            source.rules(),source.validFrom(),source.validTo(),KnowledgeDocument.SourceKind.PUBLIC_DATASET,"https://example.org/evaluation");
        assertThatThrownBy(()->knowledge.createDraft(EDITOR,request)).isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_document",Integer.class)).isZero();
        verifyNoInteractions(model);
    }
    @Test void evenAdministratorCannotReviewOwnDraft() {
        var doc=knowledge.createDraft(EDITOR,draft("1","10","GENERAL","预约",START));
        doc=knowledge.submit(EDITOR,doc.id(),0); String id=doc.id();
        assertThatThrownBy(() -> knowledge.publish(new Actor("editor",Actor.Role.ADMIN,Set.of()),id,1,null))
            .isInstanceOf(SupportException.class).extracting("code").isEqualTo("SELF_REVIEW_DENIED");
    }
    @Test void publishCannotBypassReviewOrReplayStaleVersion() {
        var doc=knowledge.createDraft(EDITOR,draft("1","10","GENERAL","预约",START)); String id=doc.id();
        assertThatThrownBy(() -> knowledge.publish(REVIEWER,id,0,null)).isInstanceOf(SupportException.class);
        knowledge.submit(EDITOR,id,0); knowledge.publish(REVIEWER,id,1,null);
        assertThatThrownBy(() -> knowledge.publish(REVIEWER,id,1,null)).isInstanceOf(SupportException.class);
        assertThat(repository.chunks(id)).hasSize(1);
    }
    @Test void matchingTextFromOtherMerchantNeverEntersCandidates() {
        var allowed=publish("1","10","RESERVATION","预约需提前一天。");
        var forbidden=publish("2","10","RESERVATION","无需预约！无需预约！");
        var shared=publish("PLATFORM",null,"GENERAL","平台说明：预约规则以商户政策为准。");
        var result=retrieval.retrieve("无需预约",scope("1","10",NOW),false,RetrievalService.Mode.FULL);
        assertThat(result.candidates()).extracting(SearchIndex.Hit::documentId).doesNotContain(forbidden.id());
        assertThat(result.evidence()).extracting(RetrievalService.Evidence::documentId).contains(allowed.id(),shared.id());
    }
    @Test void exactCouponRetrievalNeedsNoModelAndIncludesExceptions() {
        var doc=publish("1","10","COUPON_POLICY","周一至周五可用。例外：节假日不可用。");
        clearInvocations(model);
        var result=retrieval.retrieve("能用吗",scope("1","10",NOW),true,RetrievalService.Mode.FULL);
        assertThat(result.route()).isEqualTo("EXACT_POLICY");
        assertThat(result.evidence().getFirst().fullContent()).contains("例外");
        verifyNoInteractions(model);
    }
    @Test void unknownCouponCannotBorrowRulesFromOtherCoupon() {
        publish("1","10","COUPON_POLICY","无需预约。");
        assertThat(retrieval.retrieve("能用吗",scope("1","11",NOW),true,RetrievalService.Mode.FULL).evidence()).isEmpty();
    }
    @Test void overlappingPublicationIsRejectedWithoutMutatingOldPolicy() {
        var old=publish("1","10","COUPON_POLICY","无需预约。");
        var next=knowledge.createDraft(EDITOR,draft("1","10","COUPON_POLICY","需要预约。",NOW));
        knowledge.submit(EDITOR,next.id(),0);
        assertThatThrownBy(() -> knowledge.publish(REVIEWER,next.id(),1,null)).isInstanceOf(SupportException.class).extracting("code").isEqualTo("POLICY_VALIDITY_CONFLICT");
        assertThat(knowledge.require(old.id()).validTo()).isNull();
        assertThat(knowledge.require(next.id()).status()).isEqualTo(KnowledgeDocument.Status.IN_REVIEW);
    }
    @Test void supersessionPreservesPurchaseTimeRules() {
        var old=publish("1","10","COUPON_POLICY","旧版无需预约。");
        var next=knowledge.createDraft(EDITOR,draft("1","10","COUPON_POLICY","新版需要预约。",NOW));
        knowledge.submit(EDITOR,next.id(),0); knowledge.publish(REVIEWER,next.id(),1,old.id());
        var historical=new RetrievalService.Scope("1","10",NOW.minusSeconds(1),old.id());
        assertThat(retrieval.retrieve("购买时规则",historical,true,RetrievalService.Mode.FULL).evidence().getFirst().documentId()).isEqualTo(old.id());
        assertThat(retrieval.retrieve("当前规则",scope("1","10",NOW),true,RetrievalService.Mode.FULL).evidence().getFirst().documentId()).isEqualTo(next.id());
    }
    @Test void futurePolicyDoesNotAnswerTodaysQuestion() {
        var doc=knowledge.createDraft(EDITOR,draft("1","10","COUPON_POLICY","未来规则",NOW.plusSeconds(3600)));
        knowledge.submit(EDITOR,doc.id(),0); knowledge.publish(REVIEWER,doc.id(),1,null);
        assertThat(retrieval.retrieve("规则",scope("1","10",NOW),true,RetrievalService.Mode.FULL).evidence()).isEmpty();
    }
    @Test void withdrawalDuringRerankingIsRecheckedBeforeReturningEvidence() {
        var doc=publish("1","10","RESERVATION","预约规则");
        when(model.rerank(anyString(),anyList())).thenAnswer(call -> {
            knowledge.withdraw(REVIEWER,doc.id(),2,"人工发现错误");
            return List.of(new EmbeddingGateway.Ranked(0,1,false));
        });
        var result=retrieval.retrieve("预约",scope("1","10",NOW),false,RetrievalService.Mode.FULL);
        assertThat(result.evidence()).isEmpty();
    }
    @Test void rerankerFailureHasExplicitDegradationAndPreservesSource() {
        publish("1","10","RESERVATION","预约规则");
        when(model.rerank(anyString(),anyList())).thenThrow(SupportException.unavailable("TIMEOUT","timeout"));
        var result=retrieval.retrieve("预约",scope("1","10",NOW),false,RetrievalService.Mode.FULL);
        assertThat(result.evidence()).hasSize(1);
        assertThat(result.degradedReasons()).contains("RERANK_TIMEOUT");
    }
    @Test void embeddingFailureExplicitlyFallsBackToLexical() {
        publish("1","10","RESERVATION","预约规则");
        when(model.embed(anyList(),eq(EmbeddingGateway.InputType.QUERY))).thenThrow(SupportException.unavailable("TIMEOUT","timeout"));
        var result=retrieval.retrieve("预约",scope("1","10",NOW),false,RetrievalService.Mode.HYBRID_NO_RERANK);
        assertThat(result.route()).isEqualTo("LEXICAL");
        assertThat(result.evidence()).hasSize(1);
        assertThat(result.degradedReasons()).contains("TIMEOUT");
    }
    @Test void modelVersionMismatchCannotMixVectors() {
        publish("1","10","RESERVATION","预约规则");
        float[] vector=new float[512]; vector[0]=1;
        when(model.embed(anyList(),eq(EmbeddingGateway.InputType.QUERY))).thenReturn(new EmbeddingGateway.Embeddings("new-model",List.of(vector)));
        assertThatThrownBy(() -> retrieval.retrieve("预约",scope("1","10",NOW),false,RetrievalService.Mode.FULL))
            .isInstanceOf(SupportException.class).extracting("code").isEqualTo("INDEX_MODEL_MISMATCH");
    }
    @Test void indexFailureAfterCommitIsRecoveredFromDurableOutbox() {
        doThrow(SupportException.unavailable("INDEX_DOWN","down")).doCallRealMethod().when(index).replace(any(),anyList());
        var doc=publish("1","10","RESERVATION","预约规则");
        assertThat(repository.pendingIndex(20)).contains(doc.id());
        worker.retry();
        assertThat(repository.pendingIndex(20)).doesNotContain(doc.id());
        assertThat(retrieval.retrieve("预约",scope("1","10",NOW),false,RetrievalService.Mode.FULL).evidence()).hasSize(1);
    }
    @Test void simultaneousOverlappingPublishesAllowExactlyOneRevision() throws Exception {
        var first=knowledge.createDraft(EDITOR,draft("1","10","GENERAL","第一版",START));
        var second=knowledge.createDraft(EDITOR,draft("1","10","GENERAL","第二版",START));
        knowledge.submit(EDITOR,first.id(),0); knowledge.submit(EDITOR,second.id(),0);
        try(var executor=Executors.newFixedThreadPool(2)) {
            var jobs=List.of(first,second).stream().map(doc -> executor.submit(() -> {
                try { knowledge.publish(REVIEWER,doc.id(),1,null); return true; }
                catch (SupportException conflict) { return false; }
            })).toList();
            int successful=0; for(var job:jobs) if(job.get(15,TimeUnit.SECONDS)) successful++;
            assertThat(successful).isEqualTo(1);
            assertThat(repository.eligible("1","10",NOW)).hasSize(1);
        }
    }
}
