package com.hmdp.support.agent;

import com.hmdp.support.business.OperationService;
import com.hmdp.support.conversation.*;
import com.hmdp.support.observability.ExecutionTrace;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.util.concurrent.*;

@Component
@ConditionalOnProperty(name="support.worker-enabled",havingValue="true",matchIfMissing=true)
public class SupportWorker {
    private final ConversationStore conversations;
    private final AgentEngine agent;
    private final OperationService operations;
    private final MemoryService memory;
    private final com.hmdp.support.cases.CaseService cases;
    private final ExecutionTrace traces;
    private final ExecutorService executor=Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore slots=new Semaphore(4);
    public SupportWorker(ConversationStore conversations,AgentEngine agent,OperationService operations,MemoryService memory,com.hmdp.support.cases.CaseService cases,ExecutionTrace traces) { this.conversations=conversations; this.agent=agent; this.operations=operations; this.memory=memory; this.cases=cases; this.traces=traces; }
    @Scheduled(fixedDelayString="${support.worker-poll-ms:1000}")
    public void poll() {
        cases.recoverUnknownOperations();
        for(String id:operations.runnable()) {
            if(!slots.tryAcquire()) break;
            executor.submit(()-> { try(var scope=traces.operation(id)) { operations.process(id); } finally { slots.release(); } });
        }
        for(String id:conversations.runnable()) {
            if(!slots.tryAcquire()) break;
            executor.submit(()-> { try { conversations.claim(id).ifPresent(lease -> { try(var scope=traces.turn(lease)) { agent.run(lease); } }); } finally { slots.release(); } });
        }
    }
    @Scheduled(fixedDelay=60000) public void purgeExpiredPreferences() { memory.purgeExpired(); }
    @PreDestroy public void stop() { executor.shutdownNow(); }
}
