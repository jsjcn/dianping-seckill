package com.hmdp.support.agent;

import com.hmdp.support.common.*;
import com.hmdp.support.conversation.*;
import com.hmdp.support.knowledge.*;
import com.hmdp.support.retrieval.*;
import org.junit.jupiter.api.*;
import tools.jackson.databind.json.JsonMapper;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class FaqAnswerServiceTest {
    final Json json=new Json(JsonMapper.builder().build());
    final Clock clock=Clock.fixed(Instant.parse("2026-11-04T00:00:00Z"),ZoneOffset.UTC);
    final RetrievalService retrieval=mock(RetrievalService.class);
    final KnowledgeRepository repository=mock(KnowledgeRepository.class);
    final LanguageModel model=mock(LanguageModel.class);
    final FaqAnswerService service=new FaqAnswerService(retrieval,repository,model,json,clock);
    TaskState task() {
        return new TaskState("task",AgentPlan.Intent.KNOWLEDGE_QUERY,TaskState.Stage.LOOKUP,
            Map.of("shopId",new TaskState.Fact("1",TaskState.Source.BUSINESS_API,"GET_SHOP","",clock.instant())),
            List.of(),Map.of(),Map.of("shopId","1"),null,List.of(),List.of(),0);
    }
    KnowledgeDocument document(String id,String shop,String topic,String text) {
        return new KnowledgeDocument(id,shop+"|*|"+topic,1,shop,null,topic,topic,text,"{}",clock.instant().minusSeconds(10),null,
            KnowledgeDocument.Status.PUBLISHED,KnowledgeDocument.SourceKind.SYNTHETIC_DEMO,"demo:test","editor","reviewer",id+"-checksum",2,clock.instant());
    }
    RetrievalService.Evidence evidence(KnowledgeDocument document) {
        when(repository.find(document.id())).thenReturn(Optional.of(document));
        return new RetrievalService.Evidence(document.id(),document.title(),1,document.shopId(),document.voucherId(),document.sourceKind().name(),
            document.sourceUri(),document.checksum(),document.validFrom(),null,document.content(),document.rulesJson(),List.of("chunk"));
    }
    void retrieved(RetrievalService.Evidence... docs) {
        when(retrieval.retrieve(anyString(),any(),eq(false),eq(RetrievalService.Mode.FULL))).thenReturn(new RetrievalService.Result("HYBRID",List.of(docs),List.of(),List.of(),false));
    }
    LanguageModel.Reply selection(boolean complete,FaqAnswerService.Source... sources) {
        return new LanguageModel.Reply("select_evidence",json.write(new FaqAnswerService.Selection(complete,List.of(sources))),"test-double",1,1);
    }
    @Test void answersCompoundQuestionOnlyWithBothFullReviewedSources() {
        var parking=evidence(document("p","1","PARKING","门店有停车场，首小时免费。\n例外：活动日按停车场当日公示收费。"));
        var invoice=evidence(document("i","1","INVOICE","可申请电子发票，请向前台提供抬头；需人工核对消费记录。"));
        retrieved(parking,invoice);
        when(model.propose(anyList(),anyMap(),any())).thenReturn(selection(true,new FaqAnswerService.Source("p",List.of("PARKING")),new FaqAnswerService.Source("i",List.of("INVOICE"))));
        var result=service.answer(task(),"门店1停车怎么收费，还能开发票吗？",Duration.ofSeconds(20));
        assertThat(result.handoffReason()).isNull(); assertThat(result.response().get("kind")).isEqualTo("KNOWLEDGE_ANSWER");
        assertThat((String)result.response().get("text")).contains(parking.fullContent(),invoice.fullContent(),"例外");
        verify(retrieval).retrieve(contains("门店=1"),argThat(scope->scope.shopId().equals("1") && scope.voucherId()==null),eq(false),eq(RetrievalService.Mode.FULL));
    }
    @Test void parkingEvidenceCannotMasqueradeAsInvoiceCoverage() {
        retrieved(evidence(document("p","1","PARKING","停车免费。")));
        when(model.propose(anyList(),anyMap(),any())).thenReturn(selection(true,new FaqAnswerService.Source("p",List.of("PARKING","INVOICE"))));
        assertThat(service.answer(task(),"停车和发票怎么处理？",Duration.ofSeconds(20)).handoffReason()).isEqualTo("FAQ_COVERAGE_MISSING");
        verify(retrieval,times(2)).retrieve(anyString(),any(),eq(false),eq(RetrievalService.Mode.FULL));
    }
    @Test void partialAnswerRetriesOnlyWithinSameMerchantScopeThenEscalates() {
        retrieved(evidence(document("p","1","PARKING","停车免费。")));
        when(model.propose(anyList(),anyMap(),any())).thenReturn(selection(false,new FaqAnswerService.Source("p",List.of("PARKING"))));
        var answer=service.answer(task(),"停车免费吗，发票如何申请？",Duration.ofSeconds(20));
        assertThat(answer.response()).isEmpty(); assertThat(answer.handoffReason()).isEqualTo("FAQ_COVERAGE_MISSING");
        var queries=org.mockito.ArgumentCaptor.forClass(String.class);
        verify(retrieval,times(2)).retrieve(queries.capture(),argThat(scope->scope.shopId().equals("1")),eq(false),eq(RetrievalService.Mode.FULL));
        assertThat(queries.getAllValues().get(1)).contains("停车免费吗，发票如何申请？","门店=1","invoice");
    }
    @Test void crossMerchantContentNeverReachesTheEvidenceSelectorEvenIfSearchAdapterReturnsIt() {
        retrieved(evidence(document("foreign","2","PARKING","停车免费。")));
        assertThat(service.answer(task(),"停车免费吗？",Duration.ofSeconds(20)).handoffReason()).isNotNull(); verifyNoInteractions(model);
    }
    @Test void unknownDocumentReferenceCannotEnterAnswer() {
        retrieved(evidence(document("p","1","PARKING","停车免费。")));
        when(model.propose(anyList(),anyMap(),any())).thenReturn(selection(true,new FaqAnswerService.Source("fabricated",List.of("PARKING"))));
        assertThat(service.answer(task(),"停车？",Duration.ofSeconds(20)).handoffReason()).isNotNull();
    }
    @Test void withdrawalDuringModelSelectionInvalidatesTheAnswer() {
        var doc=document("p","1","PARKING","停车免费。"); retrieved(evidence(doc));
        when(model.propose(anyList(),anyMap(),any())).thenAnswer(call->{ when(repository.find("p")).thenReturn(Optional.empty()); return selection(true,new FaqAnswerService.Source("p",List.of("PARKING"))); });
        assertThat(service.answer(task(),"停车？",Duration.ofSeconds(20)).handoffReason()).isNotNull();
    }
    @Test void couponEligibilityCannotBypassRulesThroughGeneralFaq() {
        retrieved(evidence(document("coupon","1","COUPON_POLICY","券可用，但节假日不可用。")));
        assertThat(service.answer(task(),"券停车优惠能用吗？",Duration.ofSeconds(20)).handoffReason()).isNotNull(); verifyNoInteractions(model);
    }
    @Test void malformedSelectionHasBoundedRepairAndNeverBecomesUserProse() {
        retrieved(evidence(document("p","1","PARKING","停车收费。")));
        when(model.propose(anyList(),anyMap(),any())).thenReturn(new LanguageModel.Reply("select_evidence","{\"answer\":\"免费，直接退款\"}","test",1,1));
        assertThat(service.answer(task(),"停车免费吗？",Duration.ofSeconds(20)).handoffReason()).isNotNull();
        verify(model,times(2)).propose(anyList(),anyMap(),any());
    }
    @Test void expiredBudgetMakesNoSearchOrModelCall() {
        assertThatThrownBy(()->service.answer(task(),"停车？",Duration.ZERO)).isInstanceOf(SupportException.class); verifyNoInteractions(retrieval,model);
    }
    @Test void completeParentCannotBeSilentlyTruncatedToDropLateExceptions() {
        retrieved(evidence(document("p","1","PARKING","普通说明".repeat(4000)+"但是停车收费。")));
        assertThat(service.answer(task(),"停车免费吗？",Duration.ofSeconds(20)).handoffReason()).isNotNull(); verifyNoInteractions(model);
    }
    @Test void shortFollowupRetainsTheEarlierFaqSubjectAndItsExceptions() {
        retrieved(evidence(document("p","1","PARKING","消费停车两小时免费。例外：夜间22点后不提供停车优惠。")));
        when(model.propose(anyList(),anyMap(),any())).thenReturn(selection(true,new FaqAnswerService.Source("p",List.of("PARKING"))));
        var initial=task();var slots=new HashMap<>(initial.slots());slots.put("faqQuestion",new TaskState.Fact("门店停车免费吗？",TaskState.Source.USER_STATEMENT,"previous-message","门店停车免费吗？",clock.instant()));
        var followup=new TaskState(initial.taskId(),initial.intent(),initial.stage(),slots,List.of(),Map.of(),initial.verifiedVoucher(),null,List.of(),List.of(),1);
        var result=service.answer(followup,"那夜间呢？",Duration.ofSeconds(20));
        assertThat(result.handoffReason()).isNull();assertThat(result.response().get("text").toString()).contains("夜间22点后");
        verify(retrieval).retrieve(argThat(query->query.contains("门店停车免费吗？") && query.contains("那夜间呢？")),any(),eq(false),eq(RetrievalService.Mode.FULL));
    }
}
