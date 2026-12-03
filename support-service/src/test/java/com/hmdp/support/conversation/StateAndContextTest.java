package com.hmdp.support.conversation;

import com.hmdp.support.agent.*;
import com.hmdp.support.common.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class StateAndContextTest {
    private final Clock clock=Clock.fixed(Instant.parse("2026-11-04T04:00:00Z"),ZoneOffset.UTC);
    private AgentPlan plan(AgentPlan.SlotUpdate... updates) { return new AgentPlan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.ORDER_QUERY,false,"",List.of(updates),List.of(),"",AgentPlan.ReadTool.GET_ORDER,List.of(),""); }
    @Test void changingOrderInvalidatesReceiptAndPendingAction() {
        var old=new TaskState("t",AgentPlan.Intent.CANCEL_ORDER,TaskState.Stage.AWAITING_CONFIRMATION,
            Map.of("orderId",new TaskState.Fact("100",TaskState.Source.USER_STATEMENT,"m1","订单100",clock.instant())),
            List.of(),Map.of("orderId","100","status","UNPAID"),Map.of(),"cancel-old",List.of(),List.of(),1);
        var next=new StateReducer(clock).applyUserUpdates(old,plan(new AgentPlan.SlotUpdate("orderId","200","订单200")),"m2","换成订单200");
        assertThat(next.value("orderId")).isEqualTo("200"); assertThat(next.verifiedOrder()).isEmpty(); assertThat(next.pendingOperationId()).isNull();
    }
    @Test void sourceQuoteDoesNotPermitInventingAnotherId() {
        var reducer=new StateReducer(clock);
        assertThatThrownBy(() -> reducer.applyUserUpdates(TaskState.create(AgentPlan.Intent.ORDER_QUERY),
            plan(new AgentPlan.SlotUpdate("orderId","999","订单100")),"m","查订单100"))
            .isInstanceOf(SupportException.class).extracting("code").isEqualTo("SLOT_NEEDS_CLARIFICATION");
    }
    @Test void invoiceNumberCannotBecomeOrderEvenWhenModelQuotesOnlyDigits() {
        var reducer=new StateReducer(clock);
        for(String message:List.of("请查询发票编号85632","I need to see my bill #85632","Find invoice number 85632")) {
            assertThatThrownBy(()->reducer.applyUserUpdates(TaskState.create(AgentPlan.Intent.ORDER_QUERY),
                plan(new AgentPlan.SlotUpdate("orderId","85632","85632")),"m",message))
                .isInstanceOf(SupportException.class).extracting("code").isEqualTo("ENTITY_KIND_MISMATCH");
        }
    }
    @Test void realOrderCanBeProvidedAlongsideAnInvoiceAndAsShortClarification() {
        var reducer=new StateReducer(clock);
        for(String message:List.of("发票85632对应订单123","invoice 85632, order 123","123","发票123对应订单123")) {
            var result=reducer.applyUserUpdates(TaskState.create(AgentPlan.Intent.ORDER_QUERY),
                plan(new AgentPlan.SlotUpdate("orderId","123","123")),"m",message);
            assertThat(result.value("orderId")).isEqualTo("123");
            assertThat(result.verifiedOrder()).isEmpty();
        }
    }
    @Test void relativeDateAndExplicitChineseClockAreValidatedDeterministically() {
        var next=new StateReducer(clock).applyUserUpdates(TaskState.create(AgentPlan.Intent.COUPON_CONSULTATION),
            plan(new AgentPlan.SlotUpdate("visitDate","2026-11-05","明天"),new AgentPlan.SlotUpdate("visitTime","18:00","晚上六点")),"m","明天晚上六点");
        assertThat(next.value("visitDate")).isEqualTo("2026-11-05"); assertThat(next.value("visitTime")).isEqualTo("18:00");
    }
    @Test void vagueEveningCannotBeConvertedToArbitraryExactTime() {
        assertThatThrownBy(() -> new StateReducer(clock).applyUserUpdates(TaskState.create(AgentPlan.Intent.COUPON_CONSULTATION),
            plan(new AgentPlan.SlotUpdate("visitTime","18:00","晚上")),"m","晚上去"))
            .isInstanceOf(SupportException.class);
    }
    @Test void claimedPaymentIsNotAcceptedAsBusinessFact() {
        var state=TaskState.create(AgentPlan.Intent.CANCEL_ORDER);
        var proposal=new AgentPlan(AgentPlan.Action.PROPOSE_ACTION,AgentPlan.Intent.CANCEL_ORDER,false,"",List.of(),List.of(),"",AgentPlan.ReadTool.NONE,List.of(),"");
        assertThatThrownBy(() -> new ActionGate().validate(proposal,state)).isInstanceOf(SupportException.class);
    }
    @Test void contextRetainsProvenanceAndNeverPromotesUserStatementToVerifiedFact() {
        Json json=new Json(JsonMapper.builder().build()); var state=TaskState.create(AgentPlan.Intent.ORDER_QUERY);
        state=new StateReducer(clock).applyUserUpdates(state,plan(new AgentPlan.SlotUpdate("orderId","123","订单123")),"m","订单123");
        int budget=AgentPlanner.reservedTokenUpperBound(json)+4000;
        var result=new ContextBuilder(json,clock).build("进度如何",state,List.of(),List.of(),List.of(),budget);
        var tree=json.tree(result.json());
        assertThat(tree.path("taskSummary").path("userStatementsNotIndependentlyVerified").path("orderId").asText()).isEqualTo("123");
        assertThat(tree.path("taskSummary").path("verifiedFacts").isEmpty()).isTrue();
        assertThat(result.conservativeTokenUpperBound()).isLessThanOrEqualTo(budget);
    }
    @Test void expiredPreferencesAreOmittedFromContext() {
        Json json=new Json(JsonMapper.builder().build());
        var memory=new ContextBuilder.Memory("old","diet","过期偏好","m",clock.instant().minusSeconds(1));
        assertThat(new ContextBuilder(json,clock).build("你好",TaskState.create(AgentPlan.Intent.GENERAL),List.of(),List.of(memory),List.of(),AgentPlanner.reservedTokenUpperBound(json)+4000).json()).doesNotContain("过期偏好");
    }
    private TaskState selectedEntities() {
        Map<String,TaskState.Fact> slots=new HashMap<>();
        Map.of("orderId","100","voucherId","10","voucherName","旧券","shopId","1","shopName","旧门店","visitDate","2026-11-05","faqQuestion","停车怎么收费")
            .forEach((key,value)->slots.put(key,new TaskState.Fact(value,TaskState.Source.USER_STATEMENT,"previous",value,clock.instant())));
        return new TaskState("t",AgentPlan.Intent.KNOWLEDGE_QUERY,TaskState.Stage.AWAITING_CONFIRMATION,slots,List.of(),Map.of("orderId","100"),Map.of("voucherId","10","shopId","1"),"old-cancel",List.of(),List.of(),1);
    }
    @Test void changingVoucherDropsOldOrderAndMerchantButRetainsExplicitVisitConditions() {
        var next=new StateReducer(clock).applyUserUpdates(selectedEntities(),plan(new AgentPlan.SlotUpdate("voucherId","20","券20")),"m","换成券20");
        assertThat(next.value("voucherId")).isEqualTo("20");assertThat(next.value("visitDate")).isEqualTo("2026-11-05");
        assertThat(next.values()).doesNotContainKeys("orderId","shopId","shopName","voucherName","faqQuestion");
        assertThat(next.verifiedOrder()).isEmpty();assertThat(next.verifiedVoucher()).isEmpty();assertThat(next.pendingOperationId()).isNull();
    }
    @Test void changingShopDropsDependentOrderAndVoucherEvenWhenUserOriginallyProvidedThem() {
        var next=new StateReducer(clock).applyUserUpdates(selectedEntities(),plan(new AgentPlan.SlotUpdate("shopId","2","门店2")),"m","换成门店2");
        assertThat(next.value("shopId")).isEqualTo("2");assertThat(next.values()).doesNotContainKeys("orderId","voucherId","voucherName","shopName");
        assertThat(next.verifiedOrder()).isEmpty();assertThat(next.verifiedVoucher()).isEmpty();
    }
    @Test void sameMessageExplicitParentAndChildRemainAvailableForBusinessVerification() {
        var next=new StateReducer(clock).applyUserUpdates(selectedEntities(),plan(new AgentPlan.SlotUpdate("shopId","2","门店2"),new AgentPlan.SlotUpdate("voucherId","10","券10")),"m","门店2的券10");
        assertThat(next.value("voucherId")).isEqualTo("10");assertThat(next.value("shopId")).isEqualTo("2");assertThat(next.value("orderId")).isNull();
    }
    @Test void changingOrderDropsEvenPreviouslyUserSelectedCoupon() {
        var next=new StateReducer(clock).applyUserUpdates(selectedEntities(),plan(new AgentPlan.SlotUpdate("orderId","200","订单200")),"m","订单200");
        assertThat(next.value("orderId")).isEqualTo("200");assertThat(next.values()).doesNotContainKeys("voucherId","shopId","voucherName","shopName");
    }
}
