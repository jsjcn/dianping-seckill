package com.hmdp.support.conversation;

import com.hmdp.support.agent.AgentPlan;
import com.hmdp.support.retrieval.RetrievalService;
import java.time.Instant;
import java.util.*;

public record TaskState(String taskId, AgentPlan.Intent intent, Stage stage, Map<String,Fact> slots,
                        List<RetrievalService.Evidence> evidence, Map<String,Object> verifiedOrder,
                        Map<String,Object> verifiedVoucher, String pendingOperationId,
                        List<String> missingSlots, List<String> issues, long revision) {
    public enum Stage { COLLECTING, LOOKUP, READY, AWAITING_CONFIRMATION, AWAITING_HUMAN, ANSWERED, CLOSED }
    public enum Source { USER_STATEMENT, BUSINESS_API, REVIEWED_POLICY, OPT_IN_MEMORY }
    public record Fact(String value, Source source, String sourceId, String quote, Instant observedAt) {}
    public TaskState {
        slots=Map.copyOf(slots); evidence=List.copyOf(evidence); verifiedOrder=Map.copyOf(verifiedOrder);
        verifiedVoucher=Map.copyOf(verifiedVoucher); missingSlots=List.copyOf(missingSlots); issues=List.copyOf(issues);
    }
    public static TaskState create(AgentPlan.Intent intent) {
        return new TaskState(UUID.randomUUID().toString(),intent,Stage.COLLECTING,Map.of(),List.of(),Map.of(),Map.of(),null,List.of(),List.of(),0);
    }
    public String value(String key) { Fact fact=slots.get(key); return fact==null ? null : fact.value(); }
    public TaskState withStage(Stage next) { return new TaskState(taskId,intent,next,slots,evidence,verifiedOrder,verifiedVoucher,pendingOperationId,missingSlots,issues,revision+1); }
    public Map<String,String> values() { Map<String,String> result=new HashMap<>(); slots.forEach((key,fact) -> result.put(key,fact.value())); return result; }
}
