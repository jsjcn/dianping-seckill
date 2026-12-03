package com.hmdp.support.knowledge;

import com.hmdp.support.agent.*;
import com.hmdp.support.auth.Actor;
import com.hmdp.support.common.*;
import com.hmdp.support.conversation.*;
import com.hmdp.support.policy.PolicyRules;
import com.hmdp.support.retrieval.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.NONE,properties={"support.index-path=./target/gap-test-index","support.index-retry-ms=600000","spring.datasource.url=jdbc:h2:mem:gap-test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"})
@ActiveProfiles("test")
class KnowledgeGapTest {
    @Autowired KnowledgeGapService gaps;
    @Autowired KnowledgeService knowledge;
    @Autowired KnowledgeRepository repository;
    @Autowired JdbcTemplate jdbc;
    @Autowired Json json;
    @MockitoBean EmbeddingGateway embedding;
    @MockitoBean FaqAnswerService faq;
    final Actor editor=new Actor("editor",Actor.Role.KNOWLEDGE_EDITOR,Set.of("1"));
    final Actor reviewer=new Actor("reviewer",Actor.Role.KNOWLEDGE_REVIEWER,Set.of("1"));
    final Actor agent=new Actor("agent",Actor.Role.AGENT,Set.of("1"));
    @BeforeEach void setup() {
        for(String table:List.of("knowledge_gap_regression","knowledge_gap_event","knowledge_gap","knowledge_index_event","knowledge_chunk","knowledge_document","knowledge_policy_lock","support_audit")) jdbc.update("DELETE FROM "+table);
        when(embedding.chunks(anyString())).thenAnswer(call->{String text=call.getArgument(0);return List.of(new EmbeddingGateway.Chunk(0,0,text.length(),text));});
        when(embedding.embed(anyList(),any())).thenAnswer(call->{List<?> items=call.getArgument(0);return new EmbeddingGateway.Embeddings("gap-test-embedding",items.stream().map(x->{float[] v=new float[512];v[0]=1;return v;}).toList());});
    }
    KnowledgeGapService.Gap gap() { return gaps.suggest(agent,"case-one","1",null,"门店如何开电子发票？"); }
    KnowledgeDocument draft(Actor author,String shop,String topic) {
        return knowledge.createDraft(author,new KnowledgeService.Draft(shop,topic.equals("COUPON_POLICY")?"1":null,topic,"演示发票说明","申请电子发票需提供抬头，工作人员核对消费后办理。",
            new PolicyRules(false,new PolicyRules.Expr(PolicyRules.Op.ALL,null,List.of(),List.of()),List.of()),Instant.now().minusSeconds(60),null,KnowledgeDocument.SourceKind.SYNTHETIC_DEMO,"demo:invoice"));
    }
    KnowledgeDocument publish(KnowledgeDocument doc,Actor author) { knowledge.submit(author,doc.id(),0);return knowledge.publish(reviewer,doc.id(),1,null); }
    KnowledgeGapService.Gap link(KnowledgeGapService.Gap gap,KnowledgeDocument doc) {
        return gaps.link(editor,gap.id(),new KnowledgeGapService.Link(gap.version(),doc.id(),"门店如何开电子发票？",Map.of(),"SUPPORTED"));
    }
    void answerWith(KnowledgeDocument doc,boolean supported) {
        doAnswer(call->{
            TaskState task=call.getArgument(0);
            var evidence=new RetrievalService.Evidence(doc.id(),doc.title(),doc.version(),doc.shopId(),null,doc.sourceKind().name(),doc.sourceUri(),doc.checksum(),doc.validFrom(),doc.validTo(),doc.content(),doc.rulesJson(),List.of());
            var state=new TaskState(task.taskId(),task.intent(),task.stage(),task.slots(),supported?List.of(evidence):List.of(),task.verifiedOrder(),task.verifiedVoucher(),null,List.of(),List.of(),1);
            return new FaqAnswerService.Answer(state,supported?Map.of("kind","KNOWLEDGE_ANSWER"):Map.of(),supported?null:"FAQ_COVERAGE_MISSING");
        }).when(faq).answer(any(),anyString(),any());
    }
    @Test void repeatedSuggestionIsDeduplicatedAndCommonIdentifiersAreRedacted() {
        var first=gaps.suggest(agent,"case-one","1",null,"发票问题，手机号13800008001，邮箱demo@example.com，订单99000001");
        var repeated=gaps.suggest(agent,"case-one","1",null,"发票问题，手机号13800008001，邮箱demo@example.com，订单99000001");
        assertThat(repeated.id()).isEqualTo(first.id());assertThat(repeated.occurrences()).isEqualTo(1);
        assertThat(repeated.question()).doesNotContain("13800008001","demo@example.com","99000001");
        var second=gaps.suggest(agent,"case-two","1",null,"发票问题，手机号13800008001，邮箱demo@example.com，订单99000001");
        assertThat(second.id()).isEqualTo(first.id());assertThat(second.occurrences()).isEqualTo(2);
    }
    @Test void crossMerchantAndCustomerAccessAreDenied() {
        var gap=gap();var doc=draft(editor,"1","INVOICE");
        assertThatThrownBy(()->gaps.list(new Actor("customer",Actor.Role.CUSTOMER,Set.of()),"1")).isInstanceOf(SupportException.class);
        assertThatThrownBy(()->gaps.link(new Actor("foreign",Actor.Role.KNOWLEDGE_EDITOR,Set.of("2")),gap.id(),new KnowledgeGapService.Link(0,doc.id(),"发票？",Map.of(),"SUPPORTED"))).isInstanceOf(SupportException.class);
    }
    @Test void linkingDoesNotPublishAndUnpublishedRevisionCannotCloseGap() {
        var gap=link(gap(),draft(editor,"1","INVOICE"));
        assertThat(gap.status()).isEqualTo("DRAFT_LINKED"); assertThat(knowledge.require(gap.linkedDocumentId()).status()).isEqualTo(KnowledgeDocument.Status.DRAFT);
        assertThatThrownBy(()->gaps.verify(reviewer,gap.id(),gap.version())).isInstanceOf(SupportException.class).extracting("code").isEqualTo("CORRECTION_NOT_PUBLISHED");verifyNoInteractions(faq);
    }
    @Test void onlyReviewedRevisionThatActuallyAnswersTheRegressionCanResolveGap() {
        var doc=draft(editor,"1","INVOICE");var gap=link(gap(),doc);doc=publish(doc,editor);answerWith(doc,false);
        var failed=gaps.verify(reviewer,gap.id(),gap.version());assertThat(failed.status()).isEqualTo("REGRESSION_FAILED");
        answerWith(doc,true);var resolved=gaps.verify(reviewer,gap.id(),failed.version());assertThat(resolved.status()).isEqualTo("RESOLVED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_gap_regression",Integer.class)).isEqualTo(2);
    }
    @Test void withdrawalAutomaticallyReopensPreviouslyResolvedGap() {
        var doc=draft(editor,"1","INVOICE");var gap=link(gap(),doc);doc=publish(doc,editor);answerWith(doc,true);
        gaps.verify(reviewer,gap.id(),gap.version());knowledge.withdraw(reviewer,doc.id(),doc.stateVersion(),"发票规定发生变化");
        assertThat(gaps.reopenInvalidResolutions()).isEqualTo(1);assertThat(gaps.list(editor,"1").getFirst().status()).isEqualTo("OPEN");
        assertThat(gaps.list(editor,"1").getFirst().lastResult()).isNull();
    }
    @Test void authorCannotSelfVerifyEvenWithAdministratorRole() {
        var doc=draft(editor,"1","INVOICE");var gap=link(gap(),doc);publish(doc,editor);
        assertThatThrownBy(()->gaps.verify(new Actor("editor",Actor.Role.ADMIN,Set.of()),gap.id(),gap.version())).isInstanceOf(SupportException.class).extracting("code").isEqualTo("SELF_REVIEW_DENIED");
    }
    @Test void concurrentGapChangeCannotBeOverwrittenByLateModelResult() {
        var doc=draft(editor,"1","INVOICE");var gap=link(gap(),doc);doc=publish(doc,editor);
        when(faq.answer(any(),anyString(),any())).thenAnswer(call->{jdbc.update("UPDATE knowledge_gap SET state_version=state_version+1 WHERE id=?",gap.id());return new FaqAnswerService.Answer(call.getArgument(0),Map.of(),"FAQ_COVERAGE_MISSING");});
        assertThatThrownBy(()->gaps.verify(reviewer,gap.id(),gap.version())).isInstanceOf(SupportException.class).extracting("code").isEqualTo("GAP_CHANGED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_gap_regression",Integer.class)).isZero();
    }
    @Test void automaticFaqHandoffRecordsOnlyOncePerSourceMessage() {
        var task=new TaskState("task",AgentPlan.Intent.KNOWLEDGE_QUERY,TaskState.Stage.READY,Map.of(),List.of(),Map.of(),Map.of("shopId","1"),null,List.of(),List.of(),0);
        var lease=new ConversationStore.Lease("message-one","conversation","owner",1,"lease","停车收费吗？",0,1);
        gaps.capture(lease,task,"FAQ_COVERAGE_MISSING");gaps.capture(lease,task,"FAQ_COVERAGE_MISSING");
        assertThat(gaps.list(editor,"1")).singleElement().satisfies(item->{assertThat(item.occurrences()).isEqualTo(1);assertThat(item.kind()).isEqualTo("FAQ");});
    }
    @Test void aNewOccurrenceReopensResolvedGapWithoutDisplayingStaleSuccess() {
        var doc=draft(editor,"1","INVOICE");var gap=link(gap(),doc);doc=publish(doc,editor);answerWith(doc,true);
        gaps.verify(reviewer,gap.id(),gap.version());
        var reopened=gaps.suggest(agent,"case-two","1",null,"门店如何开电子发票？");
        assertThat(reopened.status()).isEqualTo("OPEN");assertThat(reopened.lastResult()).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_gap_regression",Integer.class)).isEqualTo(1);
    }
    @Test void couponPolicyCannotBeLinkedAsAnFaqCorrection() {
        var gap=gap();var doc=draft(editor,"1","COUPON_POLICY");
        jdbc.update("UPDATE knowledge_gap SET voucher_id='1' WHERE id=?",gap.id());
        assertThatThrownBy(()->link(gap,doc)).isInstanceOf(SupportException.class);
    }
    @Test void missingPolicyExpectationIsAValidationError() {
        var gap=gap();jdbc.update("UPDATE knowledge_gap SET kind='POLICY',voucher_id='1' WHERE id=?",gap.id());
        var doc=draft(editor,"1","COUPON_POLICY");
        assertThatThrownBy(()->gaps.link(editor,gap.id(),new KnowledgeGapService.Link(gap.version(),doc.id(),"使用要求",Map.of(),null)))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
