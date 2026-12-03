package com.hmdp.support.retrieval;

import com.hmdp.support.knowledge.*;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.Clock;

@Component
@EnableScheduling
public class KnowledgeIndexWorker implements ApplicationRunner {
    private final KnowledgeRepository repository;
    private final SearchIndex index;
    private final Clock clock;
    public KnowledgeIndexWorker(KnowledgeRepository repository, SearchIndex index, Clock clock) {
        this.repository=repository; this.index=index; this.clock=clock;
    }
    @Override public void run(ApplicationArguments args) {
        // Rebuildable index: a lost directory or previous crash cannot lose canonical knowledge.
        // Small local deployment; an external index adapter can consume the same outbox at scale.
        for (var doc : repository.published()) synchronize(doc.id());
    }
    @Scheduled(fixedDelayString="${support.index-retry-ms:10000}")
    public void retry() { for (String id : repository.pendingIndex(20)) synchronize(id); }
    public synchronized boolean synchronize(String id) {
        var optional = repository.find(id);
        if (optional.isEmpty()) return false;
        var doc = optional.get();
        try {
            if (doc.status() == KnowledgeDocument.Status.PUBLISHED) index.replace(doc, repository.chunks(id));
            else index.remove(id);
            repository.indexResult(id, true, null, clock.instant());
            return true;
        } catch (RuntimeException error) {
            repository.indexResult(id, false, error.getClass().getSimpleName(), clock.instant());
            return false;
        }
    }
}
