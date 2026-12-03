package com.hmdp.support.conversation;

import com.hmdp.support.common.*;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

@Component
public class ContextBuilder {
    public record Message(String id,String role,String content) {}
    public record Memory(String id,String key,String value,String sourceMessageId,Instant validUntil) {}
    public record Built(String json,int conservativeTokenUpperBound,List<String> omittedDocumentIds) {}
    private final Json json;
    private final Clock clock;
    public ContextBuilder(Json json,Clock clock) { this.json=json; this.clock=clock; }
    public Built build(String latest,TaskState task,List<Message> history,List<Memory> memories,List<Map<String,String>> otherTasks,int tokenBudget) {
        if(tokenBudget<4000 || tokenBudget>64000 || latest.length()>4000) throw new IllegalArgumentException("Invalid context budget");
        // UTF-8 bytes are a conservative upper bound for byte-fallback tokenizers.
        int reserve=com.hmdp.support.agent.AgentPlanner.reservedTokenUpperBound(json);
        int inputBudget=tokenBudget-reserve;
        Map<String,Object> context=new LinkedHashMap<>();
        context.put("latestMessage",latest); context.put("businessDate",LocalDate.now(clock.withZone(ZoneId.of("Asia/Shanghai"))).toString());
        context.put("timeZone","Asia/Shanghai");
        context.put("taskState",Map.of("taskId",task.taskId(),"intent",task.intent(),"stage",task.stage(),"slots",task.slots(),
            "missingSlots",task.missingSlots(),"issues",task.issues()));
        context.put("toolReceipts",Map.of("verifiedOrder",task.verifiedOrder(),"verifiedVoucher",task.verifiedVoucher()));
        context.put("resumableTasks",otherTasks);
        context.put("taskSummary",summary(task));
        List<Object> evidence=new ArrayList<>(); context.put("evidence",evidence);
        List<String> omitted=new ArrayList<>();
        if(size(context)>inputBudget) throw SupportException.conflict("CONTEXT_CORE_TOO_LARGE","当前任务信息过长，需要拆分问题");
        for(var doc:task.evidence()) {
            var item=Map.of("documentId",doc.documentId(),"version",doc.version(),"shopId",doc.shopId(),
                "sourceKind",doc.sourceKind(),"title",doc.title(),"fullContent",doc.fullContent(),"checksum",doc.checksum());
            evidence.add(item);
            if(size(context)>inputBudget) { evidence.removeLast(); omitted.add(doc.documentId()); }
        }
        List<Object> selectedMemories=new ArrayList<>(); context.put("memories",selectedMemories);
        for(var memory:memories) if(memory.validUntil().isAfter(clock.instant())) {
            selectedMemories.add(memory); if(size(context)>inputBudget) selectedMemories.removeLast();
        }
        LinkedList<Message> recent=new LinkedList<>(); context.put("history",recent);
        for(int i=history.size()-1;i>=Math.max(0,history.size()-8);i--) {
            recent.addFirst(history.get(i)); if(size(context)>inputBudget) { recent.removeFirst(); break; }
        }
        context.put("omittedEvidenceIds",omitted);
        while(size(context)>inputBudget && !recent.isEmpty()) recent.removeFirst();
        if(size(context)>inputBudget) throw SupportException.conflict("CONTEXT_EVIDENCE_BUDGET","证据超出上下文预算，需要缩小问题范围");
        return new Built(json.write(context),size(context)+reserve,List.copyOf(omitted));
    }
    private Map<String,Object> summary(TaskState task) {
        Map<String,String> stated=new TreeMap<>(),verified=new TreeMap<>();
        task.slots().forEach((key,fact) -> {
            if(fact.source()==TaskState.Source.BUSINESS_API || fact.source()==TaskState.Source.REVIEWED_POLICY) verified.put(key,fact.value());
            else stated.put(key,fact.value());
        });
        return Map.of("userStatementsNotIndependentlyVerified",stated,"verifiedFacts",verified,
            "unresolved",task.missingSlots(),"pendingOperationId",Objects.toString(task.pendingOperationId(),""));
    }
    private int size(Object value) { return json.write(value).getBytes(StandardCharsets.UTF_8).length; }
}
