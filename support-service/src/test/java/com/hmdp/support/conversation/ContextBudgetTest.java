package com.hmdp.support.conversation;

import com.hmdp.support.agent.*;
import com.hmdp.support.common.*;
import com.hmdp.support.retrieval.RetrievalService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class ContextBudgetTest {
    private final Clock clock=Clock.fixed(Instant.parse("2026-11-04T04:00:00Z"),ZoneOffset.UTC);
    private final Json json=new Json(JsonMapper.builder().build());
    private final ContextBuilder builder=new ContextBuilder(json,clock);
    private TaskState task(List<RetrievalService.Evidence> evidence) {
        return new TaskState("task",AgentPlan.Intent.COUPON_CONSULTATION,TaskState.Stage.COLLECTING,
            Map.of("shopId",new TaskState.Fact("1",TaskState.Source.USER_STATEMENT,"m1","门店1",clock.instant()),
                "voucherId",new TaskState.Fact("10",TaskState.Source.BUSINESS_API,"receipt1","券10属于门店1",clock.instant())),
            evidence,Map.of(),Map.of("voucherId","10","shopId","1"),null,List.of("visitDate"),List.of(),1);
    }
    private RetrievalService.Evidence evidence(String content) {
        return new RetrievalService.Evidence("policy-complete","测试规则",1,"1","10","SYNTHETIC_DEMO","test:context","checksum",
            Instant.parse("2026-01-01T00:00:00Z"),null,content,"{}",List.of());
    }
    @Test void budgetIncludesFullUnicodeSourceOrOmitsItIncludingItsException() {
        String content="适用规则开始："+"正常营业可使用。🍜".repeat(100)+"末尾明确例外：维护期间不能使用。";
        var state=task(List.of(evidence(content)));
        var full=builder.build("能用吗",state,List.of(),List.of(),List.of(),64000);
        var exactlyFits=builder.build("能用吗",state,List.of(),List.of(),List.of(),full.conservativeTokenUpperBound());
        assertThat(json.tree(exactlyFits.json()).path("evidence").get(0).path("fullContent").asText()).isEqualTo(content);
        assertThat(exactlyFits.omittedDocumentIds()).isEmpty();
        var base=builder.build("能用吗",task(List.of()),List.of(),List.of(),List.of(),64000);
        int narrow=base.conservativeTokenUpperBound()+256;
        var omitted=builder.build("能用吗",state,List.of(),List.of(),List.of(),narrow);
        assertThat(json.tree(omitted.json()).path("evidence").isEmpty()).isTrue();
        assertThat(omitted.omittedDocumentIds()).containsExactly("policy-complete");
        assertThat(omitted.json()).doesNotContain("适用规则开始","维护期间不能使用");
        assertThat(omitted.conservativeTokenUpperBound()).isLessThanOrEqualTo(narrow);
        assertThat(exactlyFits.conservativeTokenUpperBound()).isEqualTo(exactlyFits.json().getBytes(StandardCharsets.UTF_8).length+AgentPlanner.reservedTokenUpperBound(json));
    }
    @Test void longHistoryCannotDisplaceCurrentFactsOrFullPolicy() {
        String policy="必须预约；例外：维护期不可用。";
        List<ContextBuilder.Message> history=new ArrayList<>();
        for(int i=0;i<200;i++) history.add(new ContextBuilder.Message("old-"+i,"USER","旧对话中的猜测："+"已经付款".repeat(2000)));
        history.add(new ContextBuilder.Message("recent1","USER","改成明天"));
        history.add(new ContextBuilder.Message("recent2","ASSISTANT","请补充时间"));
        int budget=AgentPlanner.reservedTokenUpperBound(json)+5000;
        var result=builder.build("18:00",task(List.of(evidence(policy))),history,List.of(),List.of(),budget);
        var tree=json.tree(result.json());
        assertThat(tree.path("latestMessage").asText()).isEqualTo("18:00");
        assertThat(tree.path("history").size()).isEqualTo(2);
        assertThat(tree.path("evidence").get(0).path("fullContent").asText()).isEqualTo(policy);
        assertThat(tree.path("taskSummary").path("verifiedFacts").path("voucherId").asText()).isEqualTo("10");
        assertThat(result.json()).doesNotContain("旧对话中的猜测","已经付款");
        assertThat(result.conservativeTokenUpperBound()).isLessThanOrEqualTo(budget);
    }
    @Test void oversizedCoreIsRejectedInsteadOfSilentlyLosingBusinessState() {
        var original=task(List.of());
        var tooLarge=new TaskState(original.taskId(),original.intent(),original.stage(),original.slots(),List.of(),
            Map.of("orderId","100","businessExplanation","完整业务说明".repeat(6000)),Map.of(),null,List.of(),List.of(),1);
        assertThatThrownBy(()->builder.build("继续",tooLarge,List.of(),List.of(),List.of(),24000))
            .isInstanceOf(SupportException.class).extracting("code").isEqualTo("CONTEXT_CORE_TOO_LARGE");
    }
    @Test void memoryExpiryBoundaryAndDifferentPreferredShopCannotOverwriteTaskScope() {
        var memories=List.of(new ContextBuilder.Memory("expired","RESPONSE_STYLE","DETAILED","consent1",clock.instant()),
            new ContextBuilder.Memory("valid","PREFERRED_SHOP","2","consent2",clock.instant().plusSeconds(1)));
        var result=builder.build("这家店的券",task(List.of()),List.of(),memories,List.of(),24000);
        var tree=json.tree(result.json());
        assertThat(tree.path("memories").size()).isEqualTo(1);
        assertThat(tree.path("memories").get(0).path("value").asText()).isEqualTo("2");
        assertThat(tree.path("taskState").path("slots").path("shopId").path("value").asText()).isEqualTo("1");
        assertThat(tree.path("taskSummary").path("verifiedFacts").has("shopId")).isFalse();
    }
}
