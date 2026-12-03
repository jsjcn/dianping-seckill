package com.hmdp.support.agent;

import com.hmdp.support.common.*;
import com.hmdp.support.conversation.TaskState;
import com.hmdp.support.policy.*;
import com.hmdp.support.retrieval.RetrievalService;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

@Service
public class PolicyAnswerService {
    public record Answer(TaskState task,Map<String,Object> response,String handoffReason) {}
    private final RetrievalService retrieval;
    private final PolicyEngine rules;
    private final Json json;
    private final Clock clock;
    public PolicyAnswerService(RetrievalService retrieval,PolicyEngine rules,Json json,Clock clock) { this.retrieval=retrieval; this.rules=rules; this.json=json; this.clock=clock; }
    public Answer answer(TaskState task,String question) {
        String voucher=Objects.toString(task.verifiedVoucher().get("voucherId"),null), shop=Objects.toString(task.verifiedVoucher().get("shopId"),null);
        if(voucher==null || shop==null) throw SupportException.conflict("VOUCHER_FACTS_MISSING","需要先核实券和门店");
        if(task.value("orderId")!=null && task.verifiedOrder().isEmpty()) throw SupportException.conflict("ORDER_FACTS_MISSING","需要先核实本人订单及购买时政策");
        Instant asOf=clock.instant(); String purchased=null;
        if(!task.verifiedOrder().isEmpty()) {
            if(!Objects.equals(task.verifiedOrder().get("voucherId"),voucher)) throw SupportException.conflict("ORDER_VOUCHER_MISMATCH","订单与咨询的券不一致");
            if(!Objects.equals(task.verifiedOrder().get("policySnapshotStatus"),"CAPTURED")) return handoff(task,"PURCHASE_POLICY_MISSING");
            purchased=Objects.toString(task.verifiedOrder().get("purchasedPolicyId"),null);
            asOf=Instant.parse((String)task.verifiedOrder().get("policyBoundAt"));
        }
        // Canonical entity/date/time constraints are carried separately from the natural-language query.
        String query="门店"+shop+"，券"+voucher+"；条件"+task.values()+"；问题："+question;
        if(query.length()>2000) return new Answer(task,Map.of("kind","ASK_USER","text","这条消息包含的信息较多，请先描述一个具体的券使用问题。","missingSlots",List.of()),null);
        var found=retrieval.retrieve(query,new RetrievalService.Scope(shop,voucher,asOf,purchased),true,RetrievalService.Mode.FULL);
        if(!found.completePolicyDocumentFound() || found.evidence().size()!=1) return handoff(task,"POLICY_COVERAGE_MISSING");
        var evidence=found.evidence().getFirst();
        if(purchased!=null && (!evidence.checksum().equals(task.verifiedOrder().get("purchasedPolicyChecksum")) || evidence.version()!=((Number)task.verifiedOrder().get("purchasedPolicyVersion")).intValue()))
            return handoff(task,"PURCHASE_POLICY_CHECKSUM_MISMATCH");
        var policy=json.read(evidence.rulesJson(),PolicyRules.class);
        if(question.matches("(?s).*(规则|须知|介绍|怎么用).*" ) && !question.matches("(?s).*(能用|能使用|可以用|能不能|是否).*")) {
            var reference=new TaskState(task.taskId(),task.intent(),TaskState.Stage.READY,task.slots(),found.evidence(),task.verifiedOrder(),task.verifiedVoucher(),null,List.of(),found.degradedReasons(),task.revision()+1);
            return new Answer(reference,Map.of("kind","POLICY_REFERENCE","text","以下是该券已审核的使用说明。具体能否使用，还需要结合到店日期、时段等适用条件核实。","citations",found.evidence(),"policyComplete",policy.complete()),null);
        }
        var outcome=rules.evaluate(policy,task.values());
        var updated=new TaskState(task.taskId(),task.intent(),TaskState.Stage.READY,task.slots(),found.evidence(),task.verifiedOrder(),task.verifiedVoucher(),null,
            outcome.missingSlots().stream().sorted().toList(),found.degradedReasons(),task.revision()+1);
        if(outcome.decision()==PolicyRules.Decision.UNKNOWN) {
            if(outcome.missingSlots().contains("isHoliday")) return handoff(updated,"HOLIDAY_CALENDAR_REQUIRES_VERIFICATION");
            if(outcome.missingSlots().isEmpty()) return handoff(updated,outcome.reason());
            return new Answer(updated,Map.of("kind","ASK_USER","text",questions(updated.missingSlots()),"missingSlots",updated.missingSlots(),"citations",found.evidence()),null);
        }
        String text=outcome.decision()==PolicyRules.Decision.ALLOWED ? "依据已审核政策和你提供的条件，符合该券的使用要求。" : "依据已审核政策，你提供的条件不符合该券的使用要求。";
        var matched=policy.exceptions().stream().filter(e->outcome.matchedExceptionIds().contains(e.id())).map(PolicyRules.ExceptionRule::explanation).toList();
        if(!matched.isEmpty()) text+="适用例外："+String.join("；",matched);
        return new Answer(updated,Map.of("kind","POLICY_ANSWER","text",text,"decision",outcome.decision(),"reasonCode",outcome.reason(),
            "basedOnUserConditions",task.values(),"citations",found.evidence(),"purchasePolicy",purchased!=null),null);
    }
    private static Answer handoff(TaskState task,String reason) { return new Answer(task,Map.of(),reason); }
    public static String questions(List<String> slots) {
        Map<String,String> names=Map.ofEntries(Map.entry("orderId","要处理的本人订单号"),Map.entry("voucherId","优惠券编号"),Map.entry("shopId","门店编号"),Map.entry("shopName","门店名称"),Map.entry("voucherName","优惠券名称"),
            Map.entry("visitDate","计划到店日期（例如 2026-11-05）"),Map.entry("visitTime","具体到店时间（例如 18:00）"),Map.entry("partySize","用餐人数"),Map.entry("reservationConfirmed","是否已经预约"),
            Map.entry("dineIn","是否在店内堂食"),Map.entry("voucherCount","计划使用的券数量"),Map.entry("issueDetail","遇到的问题和具体经过"),Map.entry("desiredResolution","希望如何处理"));
        return "请补充"+String.join("、",slots.stream().limit(3).map(slot->names.getOrDefault(slot,"这项条件")).toList())+"，我再继续核实。";
    }
}
