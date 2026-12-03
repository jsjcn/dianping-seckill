package com.hmdp.support.agent;

import com.hmdp.support.common.SupportException;
import com.hmdp.support.conversation.TaskState;
import org.springframework.stereotype.Component;
import java.util.*;

@Component
public class ActionGate {
    public record ValidatedQuote(String documentId,String quote) {}
    public List<ValidatedQuote> validate(AgentPlan plan,TaskState state) {
        if(state.stage()==TaskState.Stage.AWAITING_HUMAN || state.stage()==TaskState.Stage.CLOSED)
            throw SupportException.conflict("BOT_NOT_ACTIVE","当前任务由人工处理或已经结束");
        if(plan.action()==AgentPlan.Action.PROPOSE_ACTION) {
            if(plan.intent()!=AgentPlan.Intent.CANCEL_ORDER || state.verifiedOrder().isEmpty()
                || !Objects.equals(state.verifiedOrder().get("orderId"),state.value("orderId"))
                || !Objects.equals(state.verifiedOrder().get("status"),"UNPAID"))
                throw SupportException.conflict("ACTION_PRECONDITIONS_MISSING","需要先核实本人订单及未支付状态");
        }
        if(plan.action()==AgentPlan.Action.CALL_READ_TOOL) {
            String slot=switch(plan.readTool()) {
                case GET_ORDER -> "orderId"; case GET_VOUCHER -> "voucherId";
                case GET_SHOP,LIST_VOUCHERS -> "shopId"; default -> null;
            };
            if(slot!=null && state.value(slot)==null) throw SupportException.conflict("TOOL_INPUT_MISSING","业务查询缺少必要编号");
        }
        List<ValidatedQuote> checked=new ArrayList<>();
        // FAQ planner citations are never rendered. FaqAnswerService always retrieves and
        // checks current published sources again, including when the planner chose ANSWER.
        for(var quote:plan.intent()==AgentPlan.Intent.KNOWLEDGE_QUERY?List.<AgentPlan.Quote>of():plan.quotes()) {
            var evidence=state.evidence().stream().filter(doc -> doc.documentId().equals(quote.documentId())).findFirst()
                .orElseThrow(() -> SupportException.conflict("CITATION_NOT_FOUND","回答引用的文档不在已验证证据中"));
            if(!evidence.fullContent().contains(quote.quote())) throw SupportException.conflict("QUOTE_NOT_GROUNDED","回答引用的内容与原文不一致");
            checked.add(new ValidatedQuote(quote.documentId(),quote.quote()));
        }
        if(plan.action()==AgentPlan.Action.ANSWER && plan.intent()==AgentPlan.Intent.ORDER_QUERY && state.verifiedOrder().isEmpty())
            throw SupportException.conflict("ORDER_FACTS_MISSING","订单状态必须通过业务接口核实");
        if(plan.action()==AgentPlan.Action.ANSWER && plan.intent()==AgentPlan.Intent.COUPON_CONSULTATION && state.evidence().isEmpty())
            throw SupportException.conflict("POLICY_EVIDENCE_MISSING","券使用结论缺少适用政策");
        return List.copyOf(checked);
    }
}
