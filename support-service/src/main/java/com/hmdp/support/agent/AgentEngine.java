package com.hmdp.support.agent;

import com.hmdp.support.auth.Actor;
import com.hmdp.support.business.*;
import com.hmdp.support.cases.CaseService;
import com.hmdp.support.common.*;
import com.hmdp.support.observability.ExecutionTrace;
import com.hmdp.support.conversation.*;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

/** The model proposes; this bounded executor owns transitions, evidence, and business permissions. */
@Service
public class AgentEngine {
    private final AgentPlanner planner;
    private final ConversationStore conversations;
    private final ContextBuilder context;
    private final StateReducer reducer;
    private final ActionGate gate;
    private final BusinessGateway business;
    private final OperationService operations;
    private final PolicyAnswerService policies;
    private final FaqAnswerService faq;
    private final MemoryService memories;
    private final CaseService cases;
    private final Clock clock;
    public AgentEngine(AgentPlanner planner,ConversationStore conversations,ContextBuilder context,StateReducer reducer,ActionGate gate,
                       BusinessGateway business,OperationService operations,PolicyAnswerService policies,FaqAnswerService faq,MemoryService memories,CaseService cases,Clock clock) {
        this.planner=planner; this.conversations=conversations; this.context=context; this.reducer=reducer; this.gate=gate;
        this.business=business; this.operations=operations; this.policies=policies; this.faq=faq; this.memories=memories; this.cases=cases; this.clock=clock;
    }
    public void run(ConversationStore.Lease lease) {
        TaskState task=conversations.currentTask(lease); Actor owner=new Actor(lease.ownerId(),Actor.Role.CUSTOMER,Set.of());
        long deadline=System.nanoTime()+Duration.ofSeconds(110).toNanos();
        try {
            if(lease.attempts()>3 || lease.steps()>=6) { cases.handoff(lease,task,"TURN_RECOVERY_BUDGET_EXHAUSTED"); return; }
            // Dynamic business facts and policy eligibility are refreshed for every new user turn/recovery.
            task=fresh(task);
            for(int step=lease.steps();step<6;step++) {
                if(!conversations.isCurrent(lease)) return;
                if(System.nanoTime()>deadline) { cases.handoff(lease,task,"TURN_TIME_BUDGET_EXHAUSTED"); return; }
                if(!conversations.checkpoint(lease,task)) return;
                var built=context.build(lease.latestMessage(),task,conversations.history(owner,lease.conversationId()),memories.get(owner).items(),conversations.otherTasks(lease),24000);
                AgentPlan plan=planner.plan(built.json(),Duration.ofNanos(Math.max(1,deadline-System.nanoTime()))).plan();
                if(!conversations.isCurrent(lease)) return;
                if(System.nanoTime()>deadline) { cases.handoff(lease,task,"TURN_TIME_BUDGET_EXHAUSTED"); return; }
                if(step==lease.steps()) {
                    if(!plan.resumeTaskId().isBlank()) task=fresh(conversations.resumable(lease,plan.resumeTaskId()));
                    else if(plan.newTask()) task=TaskState.create(plan.intent());
                } else if(plan.intent()!=task.intent()) throw SupportException.conflict("UNEXPECTED_TASK_SWITCH","本轮处理目标需要进一步确认");
                task=reducer.applyUserUpdates(task,plan,lease.messageId(),lease.latestMessage());
                if(plan.intent()!=AgentPlan.Intent.KNOWLEDGE_QUERY && !built.omittedDocumentIds().isEmpty() && !plan.quotes().isEmpty()) throw SupportException.conflict("CITATION_CONTEXT_INCOMPLETE","当前上下文无法完整容纳引用依据");
                gate.validate(plan,task);
                switch(plan.action()) {
                    case ASK_USER -> {
                        var knownSlots=task.slots().keySet();
                        List<String> missing=plan.missingSlots().stream().filter(key->!knownSlots.contains(key)).distinct().toList();
                        String text=missing.isEmpty()?"我可以帮你核实优惠券使用条件、查询本人订单、申请取消未支付订单或受理售后。请描述要处理的问题。":PolicyAnswerService.questions(missing);
                        finish(lease,task,Map.of("kind","ASK_USER","text",text,"missingSlots",missing)); return;
                    }
                    case CALL_READ_TOOL -> {
                        String key=switch(plan.readTool()) { case GET_ORDER -> "orderId"; case GET_VOUCHER -> "voucherId"; default -> "shopId"; };
                        var result=business.read(lease.ownerId(),plan.readTool(),task.value(key)); if(!conversations.isCurrent(lease)) return;
                        if(plan.readTool()==AgentPlan.ReadTool.LIST_MY_ORDERS || plan.readTool()==AgentPlan.ReadTool.LIST_VOUCHERS) {
                            finish(lease,task,Map.of("kind","CHOICES","text",result.items().isEmpty()?"暂未找到符合条件的记录。":"请选择要咨询或处理的记录，或告诉我对应编号。","items",result.items(),"tool",result.tool())); return;
                        }
                        task=applyBusiness(task,result);
                        if(task.intent()==AgentPlan.Intent.KNOWLEDGE_QUERY && (plan.readTool()==AgentPlan.ReadTool.GET_SHOP || plan.readTool()==AgentPlan.ReadTool.GET_VOUCHER)) { answerFaq(lease,task,deadline); return; }
                        if(plan.readTool()==AgentPlan.ReadTool.GET_ORDER && task.intent()==AgentPlan.Intent.ORDER_QUERY) { finish(lease,task,orderAnswer(task)); return; }
                        if(plan.readTool()==AgentPlan.ReadTool.GET_ORDER && task.intent()==AgentPlan.Intent.CANCEL_ORDER) { proposeCancellation(lease,task); return; }
                        if(plan.readTool()==AgentPlan.ReadTool.GET_ORDER && task.intent()==AgentPlan.Intent.AFTERSALES) {
                            if(task.value("issueDetail")==null) finish(lease,task,Map.of("kind","ASK_USER","text",PolicyAnswerService.questions(List.of("issueDetail")),"missingSlots",List.of("issueDetail")));
                            else cases.handoff(lease,task,"AFTERSALES_INTAKE"); return;
                        }
                        if(plan.readTool()==AgentPlan.ReadTool.GET_SHOP && task.intent()==AgentPlan.Intent.GENERAL) {
                            finish(lease,task,Map.of("kind","BUSINESS_FACTS","text","已查询到门店信息，营业时间以业务系统记录为依据。","items",result.items())); return;
                        }
                        if(plan.readTool()==AgentPlan.ReadTool.GET_VOUCHER && task.intent()==AgentPlan.Intent.COUPON_CONSULTATION) { answerPolicy(lease,task); return; }
                    }
                    case RETRIEVE -> { if(task.intent()==AgentPlan.Intent.KNOWLEDGE_QUERY) answerFaq(lease,task,deadline); else answerPolicy(lease,task); return; }
                    case PROPOSE_ACTION -> { proposeCancellation(lease,task); return; }
                    case HANDOFF -> { cases.handoff(lease,task,task.intent()==AgentPlan.Intent.AFTERSALES?"AFTERSALES_INTAKE":"USER_REQUESTED_HANDOFF"); return; }
                    case ANSWER -> {
                        if(task.intent()==AgentPlan.Intent.COUPON_CONSULTATION) answerPolicy(lease,task);
                        else if(task.intent()==AgentPlan.Intent.KNOWLEDGE_QUERY) answerFaq(lease,task,deadline);
                        else if(task.intent()==AgentPlan.Intent.ORDER_QUERY) finish(lease,task,orderAnswer(task));
                        else if(task.intent()==AgentPlan.Intent.CANCEL_ORDER) proposeCancellation(lease,task);
                        else if(task.intent()==AgentPlan.Intent.AFTERSALES) cases.handoff(lease,task,"AFTERSALES_INTAKE");
                        else finish(lease,task,Map.of("kind","ANSWER","text","我可以帮你查询门店和优惠券、核实本人订单、取消未支付订单或提交售后问题。"));
                        return;
                    }
                }
            }
            cases.handoff(lease,task,"AGENT_STEP_BUDGET_EXHAUSTED");
        } catch(SupportException error) {
            ExecutionTrace.emit(ExecutionTrace.Event.FAILURE,ExecutionTrace.failure(error));
            if(!conversations.isCurrent(lease)) return;
            if(Set.of("SLOT_NEEDS_CLARIFICATION","UNGROUNDED_SLOT","TOOL_INPUT_MISSING","VOUCHER_FACTS_MISSING","SHOP_FACTS_MISSING","BUSINESS_ITEM_NOT_FOUND","ENTITY_SCOPE_CONFLICT","ENTITY_KIND_MISMATCH").contains(error.code()))
                finish(lease,task,Map.of("kind","ASK_USER","text",error.getMessage()+"。请提供明确的门店、券编号、本人订单号或具体条件。","reasonCode",error.code()));
            else cases.handoff(lease,task,error.code());
        } catch(RuntimeException failure) {
            ExecutionTrace.emit(ExecutionTrace.Event.FAILURE,ExecutionTrace.Code.OTHER);
            if(conversations.isCurrent(lease)) cases.handoff(lease,task,"AGENT_INTERNAL_FAILURE");
        }
    }
    private static boolean taskValueMissing(TaskState task,String key) { return task.value(key)==null; }
    private void answerFaq(ConversationStore.Lease lease,TaskState task,long deadline) {
        if(lease.latestMessage().length()<=1500 && (task.value("faqQuestion")==null || !FaqAnswerService.facets(lease.latestMessage()).equals(Set.of("GENERAL")))) {
            var slots=new HashMap<>(task.slots()); slots.put("faqQuestion",new TaskState.Fact(lease.latestMessage(),TaskState.Source.USER_STATEMENT,lease.messageId(),lease.latestMessage(),clock.instant()));
            task=new TaskState(task.taskId(),task.intent(),task.stage(),slots,task.evidence(),task.verifiedOrder(),task.verifiedVoucher(),task.pendingOperationId(),task.missingSlots(),task.issues(),task.revision()+1);
        }
        if(task.value("voucherId")!=null && !Objects.equals(task.verifiedVoucher().get("voucherId"),task.value("voucherId"))) {
            var result=business.read(lease.ownerId(),AgentPlan.ReadTool.GET_VOUCHER,task.value("voucherId"));
            if(!conversations.isCurrent(lease)) return; task=applyBusiness(task,result);
        }
        if(task.value("shopId")==null) throw SupportException.conflict("SHOP_FACTS_MISSING","请说明要咨询的门店编号");
        if(!Objects.equals(task.verifiedVoucher().get("shopId"),task.value("shopId"))) {
            var result=business.read(lease.ownerId(),AgentPlan.ReadTool.GET_SHOP,task.value("shopId"));
            if(!conversations.isCurrent(lease)) return; task=applyBusiness(task,result);
        }
        if(!conversations.checkpoint(lease,task)) return;
        var answer=faq.answer(task,lease.latestMessage(),Duration.ofNanos(Math.max(1,deadline-System.nanoTime())));
        if(!conversations.isCurrent(lease)) return;
        if(answer.handoffReason()!=null) cases.handoff(lease,answer.task(),answer.handoffReason()); else finish(lease,answer.task(),answer.response());
    }
    private void answerPolicy(ConversationStore.Lease lease,TaskState task) {
        // A new turn expires dynamic receipts, not the user's selected entity. Satisfy these
        // read-only prerequisites deterministically even when the planner goes straight to RETRIEVE.
        if(task.value("orderId")!=null && task.verifiedOrder().isEmpty()) {
            var order=business.read(lease.ownerId(),AgentPlan.ReadTool.GET_ORDER,task.value("orderId"));
            if(!conversations.isCurrent(lease)) return;
            task=applyBusiness(task,order);
        }
        if(task.verifiedVoucher().isEmpty()) {
            if(task.value("voucherId")==null) throw SupportException.conflict("VOUCHER_FACTS_MISSING","需要明确要咨询的优惠券编号");
            var voucher=business.read(lease.ownerId(),AgentPlan.ReadTool.GET_VOUCHER,task.value("voucherId"));
            if(!conversations.isCurrent(lease)) return;
            task=applyBusiness(task,voucher);
        }
        if(!conversations.checkpoint(lease,task)) return;
        var answer=policies.answer(task,lease.latestMessage());
        if(answer.handoffReason()!=null) cases.handoff(lease,answer.task(),answer.handoffReason()); else finish(lease,answer.task(),answer.response());
    }
    private void proposeCancellation(ConversationStore.Lease lease,TaskState task) {
        if(!Objects.equals(task.verifiedOrder().get("status"),"UNPAID")) {
            String status=Objects.toString(task.verifiedOrder().get("status"),"UNKNOWN");
            finish(lease,task,Map.of("kind","ACTION_UNAVAILABLE","text","当前订单状态为"+statusLabel(status)+"，不能按未支付订单取消。若有售后问题，请描述具体情况。","order",task.verifiedOrder())); return;
        }
        // Ensure the operation points to the current task before issuing the confirmation.
        if(!conversations.checkpoint(lease,task)) return;
        var operation=operations.propose(lease,task);
        var pending=new TaskState(task.taskId(),task.intent(),TaskState.Stage.AWAITING_CONFIRMATION,task.slots(),task.evidence(),task.verifiedOrder(),task.verifiedVoucher(),operation.id(),List.of(),task.issues(),task.revision()+1);
        finish(lease,pending,Map.of("kind","CONFIRM_ACTION","text","已核实该订单为未支付。请核对订单号后点击确认取消，确认前不会执行。","operation",operation,"order",task.verifiedOrder()));
    }
    private TaskState applyBusiness(TaskState task,BusinessGateway.ReadResult result) {
        if(result.items().size()!=1) throw SupportException.unavailable("BUSINESS_PROTOCOL_INVALID","业务查询未返回唯一记录");
        var item=result.items().getFirst(); Map<String,TaskState.Fact> slots=new HashMap<>(task.slots());
        for(String key:List.of("orderId","voucherId","shopId")) {
            var selected=slots.get(key);
            if(selected!=null && selected.source()==TaskState.Source.USER_STATEMENT && item.containsKey(key)
                && !selected.value().equals(item.get(key).toString()))
                throw SupportException.conflict("ENTITY_SCOPE_CONFLICT","提供的门店、优惠券或订单编号不属于同一业务记录，请核对");
        }
        for(String key:List.of("orderId","voucherId","shopId")) if(item.containsKey(key)) slots.put(key,new TaskState.Fact(item.get(key).toString(),TaskState.Source.BUSINESS_API,result.tool().name(),"",clock.instant()));
        return new TaskState(task.taskId(),task.intent(),TaskState.Stage.LOOKUP,slots,List.of(),result.tool()==AgentPlan.ReadTool.GET_ORDER?item:task.verifiedOrder(),
            result.tool()==AgentPlan.ReadTool.GET_VOUCHER || result.tool()==AgentPlan.ReadTool.GET_SHOP?item:task.verifiedVoucher(),null,List.of(),List.of(),task.revision()+1);
    }
    private static TaskState fresh(TaskState task) { return new TaskState(task.taskId(),task.intent(),TaskState.Stage.COLLECTING,task.slots(),List.of(),Map.of(),Map.of(),null,List.of(),List.of(),task.revision()+1); }
    private void finish(ConversationStore.Lease lease,TaskState task,Map<String,Object> response) {
        var finalTask=task.stage()==TaskState.Stage.AWAITING_CONFIRMATION?task:task.withStage(response.get("kind").equals("ASK_USER")?TaskState.Stage.COLLECTING:TaskState.Stage.ANSWERED);
        conversations.finish(lease,finalTask,response,(String)response.get("text"),"BOT");
    }
    private static Map<String,Object> orderAnswer(TaskState task) { return Map.of("kind","ORDER_ANSWER","text","已查询到本人订单，当前状态："+statusLabel(Objects.toString(task.verifiedOrder().get("status"),"UNKNOWN"))+"。","order",task.verifiedOrder()); }
    private static String statusLabel(String status) { return switch(status) { case "UNPAID" -> "未支付";case "PAID" -> "已支付";case "USED" -> "已使用";case "CANCELLED" -> "已取消";case "REFUND_PENDING" -> "退款处理中";case "REFUNDED" -> "已退款";case "PROCESSING" -> "订单创建处理中";case "FAILED" -> "创建失败";default -> "尚未确认"; }; }
}
