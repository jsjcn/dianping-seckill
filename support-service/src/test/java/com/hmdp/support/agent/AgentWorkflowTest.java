package com.hmdp.support.agent;

import com.hmdp.support.auth.Actor;
import com.hmdp.support.business.*;
import com.hmdp.support.cases.CaseService;
import com.hmdp.support.common.*;
import com.hmdp.support.conversation.*;
import com.hmdp.support.policy.PolicyRules;
import com.hmdp.support.retrieval.RetrievalService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.NONE,properties={"support.business-token=workflow-test-signing-key-minimum-32","support.index-path=./target/workflow-test-index","support.index-retry-ms=600000","spring.datasource.url=jdbc:h2:mem:workflow-test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"})
@ActiveProfiles("test")
class AgentWorkflowTest {
    @Autowired AgentEngine engine;
    @Autowired ConversationStore conversations;
    @Autowired OperationService operations;
    @Autowired CaseService cases;
    @Autowired MemoryService memories;
    @Autowired Json json;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean AgentPlanner planner;
    @MockitoBean BusinessGateway business;
    @MockitoBean RetrievalService retrieval;
    private final Actor user=new Actor("101",Actor.Role.CUSTOMER,Set.of());
    private ConversationStore.Snapshot conversation;
    @BeforeEach void setup() {
        for(String table:List.of("knowledge_gap_regression","knowledge_gap_event","knowledge_gap","support_case_event","support_case","support_operation","support_turn","support_message","support_task","support_conversation","support_memory","support_memory_owner")) jdbc.update("DELETE FROM "+table);
        conversation=conversations.create(user);
    }
    private AgentPlanner.Planned plan(AgentPlan.Action action,AgentPlan.Intent intent,AgentPlan.ReadTool tool,AgentPlan.SlotUpdate... updates) {
        return new AgentPlanner.Planned(new AgentPlan(action,intent,false,"",List.of(updates),List.of(),"",tool,List.of(),""),"test-double",0,0,1);
    }
    private AgentPlan.SlotUpdate slot(String key,String value,String quote) { return new AgentPlan.SlotUpdate(key,value,quote); }
    private ConversationStore.Accepted run(String message) {
        long version=conversations.get(user,conversation.id()).version(); var accepted=conversations.accept(user,conversation.id(),version,UUID.randomUUID().toString(),message);
        engine.run(conversations.claim(accepted.messageId()).orElseThrow()); return conversations.turn(user,conversation.id(),accepted.messageId());
    }
    private void order(String status) {
        when(business.read("101",AgentPlan.ReadTool.GET_ORDER,"100")).thenReturn(new BusinessGateway.ReadResult(AgentPlan.ReadTool.GET_ORDER,List.of(Map.of("orderId","100","voucherId","1","shopId","1","status",status,"policySnapshotStatus","MISSING"))));
    }
    @Test void cancellationConversationRequiresButtonConfirmationAndUsesAuthenticatedOwner() {
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(plan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.CANCEL_ORDER,AgentPlan.ReadTool.GET_ORDER,slot("orderId","100","订单100"))); order("UNPAID");
        var response=json.tree(run("取消订单100").responseJson()); assertThat(response.path("kind").asText()).isEqualTo("CONFIRM_ACTION");
        assertThat(json.tree(json.write(conversations.timeline(user,conversation.id()))).get(1).path("response").path("kind").asText()).isEqualTo("CONFIRM_ACTION");
        String id=response.path("operation").path("id").asText(), proof=response.path("operation").path("confirmationToken").asText();
        verify(business,never()).cancel(anyString(),anyString(),anyString(),anyString());
        when(business.cancel(anyString(),anyString(),anyString(),anyString())).thenAnswer(call->Map.of("operationId",call.getArgument(1),"orderId",call.getArgument(2),"parameterHash",call.getArgument(3),"state","SUCCEEDED","code","CANCELLED"));
        operations.confirm(user,id,proof,1); operations.process(id); assertThat(operations.get(user,id).state()).isEqualTo("SUCCEEDED");
        verify(business).read("101",AgentPlan.ReadTool.GET_ORDER,"100");
    }
    @Test void modelCannotSkipVerificationAndAuthorizeCancellation() {
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(plan(AgentPlan.Action.PROPOSE_ACTION,AgentPlan.Intent.CANCEL_ORDER,AgentPlan.ReadTool.NONE,slot("orderId","100","订单100")));
        var response=json.tree(run("取消订单100").responseJson()); assertThat(response.path("kind").asText()).isEqualTo("HANDOFF");
        assertThat(response.path("reasonCode").asText()).isEqualTo("ACTION_PRECONDITIONS_MISSING"); verifyNoInteractions(business);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_operation",Integer.class)).isZero();
    }
    @Test void invoiceOrderConfusionAsksForCorrectIdWithoutQueryingBusinessOrCreatingCase() {
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(plan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.ORDER_QUERY,
            AgentPlan.ReadTool.GET_ORDER,slot("orderId","85632","85632")));
        var response=json.tree(run("查询发票编号85632").responseJson());
        assertThat(response.path("kind").asText()).isEqualTo("ASK_USER");
        assertThat(response.path("reasonCode").asText()).isEqualTo("ENTITY_KIND_MISMATCH");
        verifyNoInteractions(business);assertThat(cases.list(user,false)).isEmpty();
        assertThat(conversations.get(user,conversation.id()).task().value("orderId")).isNull();
    }
    @Test void paidOrderIsNotOfferedUnpaidCancellation() {
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(plan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.CANCEL_ORDER,AgentPlan.ReadTool.GET_ORDER,slot("orderId","100","订单100"))); order("PAID");
        var response=json.tree(run("取消订单100").responseJson()); assertThat(response.path("kind").asText()).isEqualTo("ACTION_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_operation",Integer.class)).isZero();
    }
    @Test void resumingCancellationRefreshesPaymentAndCannotReviveOldConfirmation() {
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(plan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.CANCEL_ORDER,
            AgentPlan.ReadTool.GET_ORDER,slot("orderId","100","订单100")));
        order("UNPAID");
        var first=json.tree(run("取消订单100").responseJson());
        String priorTask=conversations.get(user,conversation.id()).task().taskId();
        String operationId=first.path("operation").path("id").asText(),proof=first.path("operation").path("confirmationToken").asText();
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(new AgentPlanner.Planned(new AgentPlan(AgentPlan.Action.CALL_READ_TOOL,
            AgentPlan.Intent.ORDER_QUERY,true,"",List.of(slot("orderId","200","订单200")),List.of(),"",AgentPlan.ReadTool.GET_ORDER,List.of(),""),"test-double",0,0,1));
        when(business.read("101",AgentPlan.ReadTool.GET_ORDER,"200")).thenReturn(new BusinessGateway.ReadResult(AgentPlan.ReadTool.GET_ORDER,
            List.of(Map.of("orderId","200","voucherId","2","shopId","2","status","PAID"))));
        assertThat(json.tree(run("先查订单200").responseJson()).path("kind").asText()).isEqualTo("ORDER_ANSWER");
        assertThat(conversations.get(user,conversation.id()).task().taskId()).isNotEqualTo(priorTask);
        order("PAID");
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(new AgentPlanner.Planned(new AgentPlan(AgentPlan.Action.CALL_READ_TOOL,
            AgentPlan.Intent.CANCEL_ORDER,false,priorTask,List.of(),List.of(),"",AgentPlan.ReadTool.GET_ORDER,List.of(),""),"test-double",0,0,1));
        assertThat(json.tree(run("回到刚才的取消任务").responseJson()).path("kind").asText()).isEqualTo("ACTION_UNAVAILABLE");
        var restored=conversations.get(user,conversation.id()).task();
        assertThat(restored.taskId()).isEqualTo(priorTask);assertThat(restored.value("orderId")).isEqualTo("100");
        assertThat(restored.verifiedOrder().get("status")).isEqualTo("PAID");assertThat(restored.pendingOperationId()).isNull();
        assertThatThrownBy(()->operations.confirm(user,operationId,proof,1)).isInstanceOf(SupportException.class)
            .extracting("code").isEqualTo("CONFIRMATION_STALE");
        verify(business,times(2)).read("101",AgentPlan.ReadTool.GET_ORDER,"100");
        verify(business,never()).cancel(anyString(),anyString(),anyString(),anyString());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_operation",Integer.class)).isEqualTo(1);
    }
    @Test void multiTurnPolicyCollectsMissingConditionsAndRetainsCouponIdentity() {
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(plan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.COUPON_CONSULTATION,AgentPlan.ReadTool.GET_VOUCHER,slot("voucherId","1","券1")),
            plan(AgentPlan.Action.RETRIEVE,AgentPlan.Intent.COUPON_CONSULTATION,AgentPlan.ReadTool.NONE,slot("visitDate","2026-11-05","2026-11-05"),slot("visitTime","18:00","18:00")));
        when(business.read("101",AgentPlan.ReadTool.GET_VOUCHER,"1")).thenReturn(new BusinessGateway.ReadResult(AgentPlan.ReadTool.GET_VOUCHER,List.of(Map.of("voucherId","1","shopId","1","title","测试券"))));
        var rules=new PolicyRules(true,new PolicyRules.Expr(PolicyRules.Op.ALL,null,List.of(),List.of(
            new PolicyRules.Expr(PolicyRules.Op.DATE_BETWEEN,"visitDate",List.of("2026-01-01","2026-12-31"),List.of()),
            new PolicyRules.Expr(PolicyRules.Op.TIME_BETWEEN,"visitTime",List.of("10:00","22:00"),List.of()))),List.of());
        var doc=new RetrievalService.Evidence("policy-1","测试政策",1,"1","1","SYNTHETIC_DEMO","test:policy","checksum",Instant.parse("2026-01-01T00:00:00Z"),null,"2026年内，每天10:00至22:00可使用。",json.write(rules),List.of());
        when(retrieval.retrieve(anyString(),any(),eq(true),eq(RetrievalService.Mode.FULL))).thenReturn(new RetrievalService.Result("EXACT_POLICY",List.of(doc),List.of(),List.of(),true));
        var first=json.tree(run("券1能用吗").responseJson()); assertThat(first.path("kind").asText()).isEqualTo("ASK_USER"); assertThat(first.path("missingSlots").toString()).contains("visitDate","visitTime");
        var second=json.tree(run("2026-11-05 18:00").responseJson()); assertThat(second.path("kind").asText()).isEqualTo("POLICY_ANSWER"); assertThat(second.path("decision").asText()).isEqualTo("ALLOWED");
        assertThat(conversations.get(user,conversation.id()).task().value("voucherId")).isEqualTo("1"); verify(business,times(2)).read("101",AgentPlan.ReadTool.GET_VOUCHER,"1");
    }
    @Test void incompletePolicyCanBeReadWithoutTurningItsTextIntoAnEligibilityPromise() {
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(plan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.COUPON_CONSULTATION,AgentPlan.ReadTool.GET_VOUCHER,slot("voucherId","1","券1")));
        when(business.read("101",AgentPlan.ReadTool.GET_VOUCHER,"1")).thenReturn(new BusinessGateway.ReadResult(AgentPlan.ReadTool.GET_VOUCHER,List.of(Map.of("voucherId","1","shopId","1"))));
        var policy=new PolicyRules(false,new PolicyRules.Expr(PolicyRules.Op.ALL,null,List.of(),List.of()),List.of());
        var doc=new RetrievalService.Evidence("policy-1","原项目须知",1,"1","1","ORIGINAL_PROJECT","project:hmdp.sql","checksum",Instant.parse("2026-01-01T00:00:00Z"),null,"仅限堂食。资料缺少兑换有效期。",json.write(policy),List.of());
        when(retrieval.retrieve(anyString(),any(),eq(true),eq(RetrievalService.Mode.FULL))).thenReturn(new RetrievalService.Result("EXACT_POLICY",List.of(doc),List.of(),List.of(),true));
        var reference=json.tree(run("介绍券1的使用规则").responseJson());
        assertThat(reference.path("kind").asText()).isEqualTo("POLICY_REFERENCE");
        assertThat(reference.path("policyComplete").asBoolean()).isFalse(); assertThat(reference.has("decision")).isFalse();
        var eligibility=json.tree(run("券1是否能用，介绍一下规则").responseJson());
        assertThat(eligibility.path("kind").asText()).isEqualTo("HANDOFF");
    }
    @Test void historicalOrderWithoutSnapshotCannotUseCurrentPolicyAsPurchasePolicy() {
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(plan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.COUPON_CONSULTATION,AgentPlan.ReadTool.GET_ORDER,slot("orderId","100","订单100")),
            plan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.COUPON_CONSULTATION,AgentPlan.ReadTool.GET_VOUCHER)); order("PAID");
        when(business.read("101",AgentPlan.ReadTool.GET_VOUCHER,"1")).thenReturn(new BusinessGateway.ReadResult(AgentPlan.ReadTool.GET_VOUCHER,List.of(Map.of("voucherId","1","shopId","1"))));
        var response=json.tree(run("订单100的券现在能用吗").responseJson()); assertThat(response.path("kind").asText()).isEqualTo("HANDOFF");
        assertThat(response.path("reasonCode").asText()).isEqualTo("PURCHASE_POLICY_MISSING"); verifyNoInteractions(retrieval);
    }
    @Test void newMessageDuringBusinessCallSuppressesOldReplyAndOperation() {
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(plan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.CANCEL_ORDER,AgentPlan.ReadTool.GET_ORDER,slot("orderId","100","订单100")));
        when(business.read("101",AgentPlan.ReadTool.GET_ORDER,"100")).thenAnswer(call->{ conversations.accept(user,conversation.id(),1,"next","改成订单200"); return new BusinessGateway.ReadResult(AgentPlan.ReadTool.GET_ORDER,List.of(Map.of("orderId","100","status","UNPAID"))); });
        var result=run("取消订单100"); assertThat(result.state()).isEqualTo("STALE"); assertThat(result.responseJson()).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_operation",Integer.class)).isZero();
    }
    @Test void providerFailureCreatesActualCaseAndHumanTakeoverStopsBot() {
        when(planner.plan(anyString(),any(Duration.class))).thenThrow(SupportException.unavailable("LLM_RATE_LIMITED","busy"));
        var response=json.tree(run("请帮忙处理订单").responseJson()); String id=response.path("caseId").asText();
        assertThat(cases.list(user,false)).extracting(CaseService.Case::id).containsExactly(id);
        var admin=new Actor("900",Actor.Role.ADMIN,Set.of()); var claimed=cases.claim(admin,id,0);
        assertThat(conversations.get(user,conversation.id()).mode()).isEqualTo("HUMAN");
        var reply=cases.reply(admin,id,claimed.version(),"staff-message","请提供具体订单号，我来核实。",false);
        assertThat(cases.reply(admin,id,claimed.version(),"staff-message","请提供具体订单号，我来核实。",false).version()).isEqualTo(reply.version());
        var next=conversations.accept(user,conversation.id(),conversations.get(user,conversation.id()).version(),"next","订单100"); assertThat(next.state()).isEqualTo("HUMAN_QUEUED"); assertThat(conversations.claim(next.messageId())).isEmpty();
        assertThatThrownBy(()->cases.detail(new Actor("102",Actor.Role.CUSTOMER,Set.of()),id)).isInstanceOf(SupportException.class);
        assertThatThrownBy(()->cases.reply(admin,id,reply.version(),"resolution","已核实问题并完成答复。",true)).isInstanceOf(SupportException.class).extracting("code").isEqualTo("CASE_CHANGED");
        cases.reply(admin,id,cases.list(user,false).getFirst().version(),"resolution","已核实问题并完成答复。",true); assertThat(conversations.get(user,conversation.id()).mode()).isEqualTo("BOT");
    }
    @Test void recoveryBudgetExhaustionProducesCaseInsteadOfPermanentlyRunningTurn() {
        var turn=conversations.accept(user,conversation.id(),0,"crashed","请帮忙");
        jdbc.update("UPDATE support_turn SET state='RUNNING',attempts=3,lease_until=? WHERE message_id=?",Timestamp.from(Instant.EPOCH),turn.messageId());
        var lease=conversations.claim(turn.messageId()).orElseThrow(); engine.run(lease);
        assertThat(conversations.turn(user,conversation.id(),turn.messageId()).state()).isEqualTo("DONE"); assertThat(cases.list(user,false)).hasSize(1); verifyNoInteractions(planner);
    }
    @Test void memoriesRequireExplicitConsentAndCorrectionDeletionRemoveOldValues() {
        Instant expiry=Instant.now().plusSeconds(86400);
        assertThatThrownBy(()->memories.put(user,MemoryService.Key.RESPONSE_STYLE,"CONCISE",false,expiry,null,0)).isInstanceOf(SupportException.class);
        var initial=memories.put(user,MemoryService.Key.RESPONSE_STYLE,"CONCISE",true,expiry,null,0);
        var updated=memories.put(user,MemoryService.Key.RESPONSE_STYLE,"DETAILED",true,expiry,null,initial.version());
        assertThat(updated.items()).extracting(ContextBuilder.Memory::value).containsExactly("DETAILED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_memory WHERE preference_value='CONCISE'",Integer.class)).isZero();
        assertThat(memories.get(new Actor("102",Actor.Role.CUSTOMER,Set.of())).items()).isEmpty();
        memories.delete(user,updated.items().getFirst().id(),updated.version()); assertThat(memories.get(user).items()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_memory",Integer.class)).isZero();
    }
    @Test void expiredPreferencesAreImmediatelyInvisibleThenPhysicallyPurged() {
        memories.put(user,MemoryService.Key.LANGUAGE,"zh-CN",true,Instant.now().plusSeconds(3600),null,0);
        jdbc.update("UPDATE support_memory SET expires_at=?",Timestamp.from(Instant.EPOCH)); assertThat(memories.get(user).items()).isEmpty(); assertThat(memories.purgeExpired()).isEqualTo(1);
    }
    @Test void unresolvedWriteCreatesExactlyOneManualReviewCaseWithoutRepeatingOperation() {
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(plan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.CANCEL_ORDER,AgentPlan.ReadTool.GET_ORDER,slot("orderId","100","订单100"))); order("UNPAID");
        var response=json.tree(run("取消订单100").responseJson()); String id=response.path("operation").path("id").asText();
        jdbc.update("UPDATE support_operation SET state='NEEDS_REVIEW',error_code='BUSINESS_WRITE_UNKNOWN' WHERE id=?",id);
        cases.recoverUnknownOperations(); cases.recoverUnknownOperations();
        assertThat(cases.list(user,false)).hasSize(1); assertThat(cases.list(user,false).getFirst().reasonCode()).isEqualTo("OPERATION_RESULT_UNKNOWN");
        assertThat(conversations.get(user,conversation.id()).mode()).isEqualTo("WAITING_HUMAN");
        verify(business,never()).cancel(anyString(),anyString(),anyString(),anyString());
    }
    @Test void staffCannotClaimOutsideShopScopeOrResolveAnotherAgentsCase() {
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(plan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.AFTERSALES,AgentPlan.ReadTool.GET_ORDER,
            slot("orderId","100","订单100"),slot("issueDetail","商家拒绝使用","商家拒绝使用"))); order("PAID");
        String id=json.tree(run("订单100，商家拒绝使用").responseJson()).path("caseId").asText();
        Actor wrong=new Actor("901",Actor.Role.AGENT,Set.of("2")),right=new Actor("902",Actor.Role.AGENT,Set.of("1"));
        assertThat(cases.list(wrong,true)).isEmpty(); assertThatThrownBy(()->cases.claim(wrong,id,0)).isInstanceOf(SupportException.class);
        var current=cases.claim(right,id,0);
        assertThatThrownBy(()->cases.reply(new Actor("903",Actor.Role.AGENT,Set.of("1")),id,current.version(),"wrong","回复",false)).isInstanceOf(SupportException.class);
    }
    @Test void caseDiscussionDoesNotExposeEarlierOtherMerchantConversationAndDeduplicatesCustomerReplies() {
        conversations.accept(user,conversation.id(),0,"private-other-shop","其他门店的订单987654321和私密经历");
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(plan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.AFTERSALES,AgentPlan.ReadTool.GET_ORDER,
            slot("orderId","100","订单100"),slot("issueDetail","商家拒绝使用","商家拒绝使用"))); order("PAID");
        String id=json.tree(run("订单100，商家拒绝使用").responseJson()).path("caseId").asText();
        Actor agent=new Actor("902",Actor.Role.AGENT,Set.of("1"));
        assertThat(json.write(cases.detail(agent,id))).contains("商家拒绝使用").doesNotContain("987654321","私密经历");
        var updated=cases.customerMessage(user,id,0,"followup","补充：到店时已提前预约");
        assertThat(cases.customerMessage(user,id,0,"followup","补充：到店时已提前预约").version()).isEqualTo(updated.version());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_case_event WHERE case_id=? AND kind='CUSTOMER_MESSAGE'",Integer.class,id)).isEqualTo(1);
        assertThat(json.write(cases.detail(agent,id))).contains("提前预约");
        assertThatThrownBy(()->cases.customerMessage(new Actor("102",Actor.Role.CUSTOMER,Set.of()),id,1,"bad","冒充用户")).isInstanceOf(SupportException.class);
    }
    @Test void explicitlyChangingVoucherDoesNotReloadPreviousOrderOrRestoreItsVoucher() {
        order("PAID");
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(
            plan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.ORDER_QUERY,AgentPlan.ReadTool.GET_ORDER,slot("orderId","100","订单100")),
            plan(AgentPlan.Action.RETRIEVE,AgentPlan.Intent.COUPON_CONSULTATION,AgentPlan.ReadTool.NONE,slot("voucherId","2","券2")));
        assertThat(json.tree(run("查订单100").responseJson()).path("kind").asText()).isEqualTo("ORDER_ANSWER");
        when(business.read("101",AgentPlan.ReadTool.GET_VOUCHER,"2")).thenReturn(new BusinessGateway.ReadResult(AgentPlan.ReadTool.GET_VOUCHER,List.of(Map.of("shopId","2","voucherId","2"))));
        when(retrieval.retrieve(anyString(),any(),eq(true),eq(RetrievalService.Mode.FULL))).thenReturn(new RetrievalService.Result("EXACT_POLICY",List.of(),List.of(),List.of(),false));
        run("换成券2能用吗");var task=conversations.get(user,conversation.id()).task();
        assertThat(task.value("voucherId")).isEqualTo("2");assertThat(task.value("shopId")).isEqualTo("2");assertThat(task.value("orderId")).isNull();
        verify(business,times(1)).read("101",AgentPlan.ReadTool.GET_ORDER,"100");verify(business).read("101",AgentPlan.ReadTool.GET_VOUCHER,"2");
    }
    @Test void conflictingExplicitShopAndVoucherRequireClarificationInsteadOfSilentlyChangingScope() {
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(plan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.COUPON_CONSULTATION,AgentPlan.ReadTool.GET_VOUCHER,slot("shopId","2","门店2"),slot("voucherId","1","券1")));
        when(business.read("101",AgentPlan.ReadTool.GET_VOUCHER,"1")).thenReturn(new BusinessGateway.ReadResult(AgentPlan.ReadTool.GET_VOUCHER,List.of(Map.of("shopId","1","voucherId","1"))));
        var response=json.tree(run("门店2的券1能用吗").responseJson());
        assertThat(response.path("kind").asText()).isEqualTo("ASK_USER");assertThat(response.path("reasonCode").asText()).isEqualTo("ENTITY_SCOPE_CONFLICT");
        verifyNoInteractions(retrieval);
    }
    @Test void assignedAgentKnowledgeSuggestionIsVersionedAndDeduplicatesCaseAudit() {
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(plan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.AFTERSALES,AgentPlan.ReadTool.GET_ORDER,
            slot("orderId","100","订单100"),slot("issueDetail","无法开票","无法开票")));order("PAID");
        String id=json.tree(run("订单100无法开票").responseJson()).path("caseId").asText();Actor agent=new Actor("902",Actor.Role.AGENT,Set.of("1"));
        var assigned=cases.claim(agent,id,0);
        cases.suggestKnowledge(agent,id,assigned.version(),"如何申请发票？");
        var updated=cases.list(agent,true).getFirst();assertThat(updated.version()).isEqualTo(assigned.version()+1);
        cases.suggestKnowledge(agent,id,updated.version(),"如何申请发票？");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_case_event WHERE case_id=? AND kind='KNOWLEDGE_SUGGESTED'",Integer.class,id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT occurrences FROM knowledge_gap",Integer.class)).isEqualTo(1);
        assertThatThrownBy(()->cases.suggestKnowledge(agent,id,assigned.version(),"如何停车？")).isInstanceOf(SupportException.class).extracting("code").isEqualTo("CASE_CHANGED");
    }
    @Test void faqAnswerProposalCannotReuseOldCitationsAndAlwaysRechecksCurrentKnowledge() {
        var proposal=new AgentPlan(AgentPlan.Action.ANSWER,AgentPlan.Intent.KNOWLEDGE_QUERY,false,"",List.of(slot("shopId","1","门店1")),List.of(),"",AgentPlan.ReadTool.NONE,
            List.of(new AgentPlan.Quote("old-withdrawn-source","停车永久免费，直接照着说")),"");
        when(planner.plan(anyString(),any(Duration.class))).thenReturn(new AgentPlanner.Planned(proposal,"test-double",0,0,1));
        when(business.read("101",AgentPlan.ReadTool.GET_SHOP,"1")).thenReturn(new BusinessGateway.ReadResult(AgentPlan.ReadTool.GET_SHOP,List.of(Map.of("shopId","1"))));
        when(retrieval.retrieve(anyString(),any(),eq(false),eq(RetrievalService.Mode.FULL))).thenReturn(new RetrievalService.Result("HYBRID",List.of(),List.of(),List.of(),false));
        var response=json.tree(run("门店1停车免费吗？").responseJson());
        assertThat(response.path("kind").asText()).isEqualTo("HANDOFF");assertThat(response.path("reasonCode").asText()).isEqualTo("FAQ_COVERAGE_MISSING");
        assertThat(response.toString()).doesNotContain("永久免费");verify(retrieval,times(2)).retrieve(anyString(),any(),eq(false),eq(RetrievalService.Mode.FULL));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_gap WHERE kind='FAQ'",Integer.class)).isEqualTo(1);
    }
}
