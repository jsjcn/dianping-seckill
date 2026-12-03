package com.hmdp.service.seckill;

import com.hmdp.config.SeckillProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.hmdp.service.seckill.SeckillRedisStore.*;

@Slf4j
@Component
@ConditionalOnProperty(name = "seckill.worker-enabled", havingValue = "true", matchIfMissing = true)
public class SeckillOrderWorker {
    private final StringRedisTemplate redis;
    private final SeckillRedisStore store;
    private final OrderTransactionService transactions;
    private final SeckillMaintenance maintenance;
    private final SeckillProperties properties;
    private final JdbcTemplate jdbc;
    private final String consumer = "worker-" + UUID.randomUUID();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> new Thread(r, "seckill-orders"));
    private volatile boolean running;
    private String pendingCursor = "0-0";

    public SeckillOrderWorker(StringRedisTemplate redis, SeckillRedisStore store, OrderTransactionService transactions,
                             SeckillMaintenance maintenance, SeckillProperties properties, JdbcTemplate jdbc) {
        this.redis = redis;
        this.store = store;
        this.transactions = transactions;
        this.maintenance = maintenance;
        this.properties = properties;
        this.jdbc = jdbc;
    }

    @PostConstruct
    public void start() {
        // Refuse to run with a partial migration rather than silently losing database guarantees.
        jdbc.queryForObject("SELECT COUNT(*) FROM tb_seckill_request", Long.class);
        jdbc.queryForObject("SELECT COUNT(*) FROM tb_seckill_publish", Long.class);
        Integer indexColumns = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.statistics " +
                "WHERE table_schema=DATABASE() AND table_name='tb_voucher_order' " +
                "AND index_name='uk_user_voucher' AND non_unique=0", Integer.class);
        if (!Integer.valueOf(2).equals(indexColumns)) {
            throw new IllegalStateException("Apply db/migration/V2__reliable_seckill.sql before starting");
        }
        if (properties.getMaxAttempts() < 1 || properties.getClaimIdleMillis() < 1
                || properties.getRetryBaseMillis() < 1 || properties.getPaymentTimeoutMillis() < 1
                || properties.getRetryMaxMillis() < properties.getRetryBaseMillis()) {
            throw new IllegalArgumentException("Invalid seckill recovery configuration");
        }
        if (properties.isMicrobatchEnabled()) { batchSize(); }
        running = true;
        executor.submit(() -> {
            while (running && !Thread.currentThread().isInterrupted()) {
                try {
                    ensureGroup();
                    readOnce();
                } catch (RuntimeException e) {
                    log.error("Order consumer unavailable; messages retained", e);
                    try { Thread.sleep(1000); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                }
            }
        });
    }

    public void ensureGroup() {
        try {
            redis.execute((RedisCallback<Object>) connection -> connection.execute("XGROUP",
                    bytes("CREATE"), bytes(STREAM), bytes(GROUP), bytes("0"), bytes("MKSTREAM")));
        } catch (RuntimeException e) {
            Throwable cause = e;
            while (cause != null) {
                if (cause.getMessage() != null && cause.getMessage().contains("BUSYGROUP")) { return; }
                cause = cause.getCause();
            }
            throw e;
        }
    }

    public void readOnce() {
        List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(Consumer.from(GROUP, consumer),
                StreamReadOptions.empty().count(properties.isMicrobatchEnabled() ? batchSize() : 20).block(Duration.ofSeconds(2)),
                StreamOffset.create(STREAM, ReadOffset.lastConsumed()));
        if (records != null) {
            if (properties.isMicrobatchEnabled()) { handleBatch(records); }
            else {
                for (MapRecord<String, Object, Object> record : records) {
                    try { handle(record); }
                    catch (RuntimeException e) { log.error("Order retained in pending list, message={}", record.getId(), e); }
                }
            }
            // Completion feedback must not wait for the periodic recovery scan. A failed flush
            // leaves the durable outbox intact and consumes capacity until it is repaired.
            if (!records.isEmpty() && properties.isCompletionFlushEnabled()) {
                safely("completion-feedback", maintenance::synchronizeResults);
            }
        }
    }

    private int batchSize() {
        int size = properties.getMicrobatchSize();
        if (size < 1 || size > 64) { throw new IllegalArgumentException("microbatch-size must be 1..64"); }
        return size;
    }

    /** Opportunistic batches: never wait for a batch to fill. Group only messages already read. */
    public void handleBatch(List<MapRecord<String, Object, Object>> records) {
        if (records.size() > 64) { throw new IllegalArgumentException("Too many records"); }
        Map<Long, List<MapRecord<String, Object, Object>>> groups = new LinkedHashMap<>();
        Map<String, OrderRequest> requests = new LinkedHashMap<>();
        for (MapRecord<String, Object, Object> record : records) {
            try {
                Map<Object, Object> value = record.getValue();
                OrderRequest request = new OrderRequest(positive(value, "id"), positive(value, "userId"),
                        positive(value, "voucherId"), positive(value, "acceptedAt"));
                OrderRequest authority = transactions.find(request.getId());
                if (authority == null) { authority = store.find(request.getId()); }
                if (!request.equals(authority)) {
                    store.deadLetter(record.getId().getValue(), value.toString(), "RESERVATION_MISMATCH");
                    continue;
                }
                requests.put(record.getId().getValue(), request);
                groups.computeIfAbsent(request.getVoucherId(), k -> new ArrayList<>()).add(record);
            } catch (RuntimeException e) {
                // Original path owns malformed-message handling and the bounded retry budget.
                try { handle(record); }
                catch (RuntimeException retained) { log.warn("Batch validation retained {}", record.getId(), retained); }
            }
        }
        for (List<MapRecord<String, Object, Object>> group : groups.values()) {
            List<OrderRequest> batch = new ArrayList<>();
            for (MapRecord<String, Object, Object> record : group) { batch.add(requests.get(record.getId().getValue())); }
            try {
                transactions.processBatch(batch); // Spring proxy commits before any ACK.
                for (MapRecord<String, Object, Object> record : group) { acknowledge(record); }
            } catch (RuntimeException e) {
                // A failed transaction rolls back entirely. If only ACK failed, idempotency handles replay.
                log.warn("Batch failed; falling back to individual durable processing", e);
                for (MapRecord<String, Object, Object> record : group) {
                    try { handle(record); }
                    catch (RuntimeException retained) { log.warn("Batch fallback retained {}", record.getId(), retained); }
                }
            }
        }
    }

    public void handle(MapRecord<String, Object, Object> record) {
        OrderRequest request;
        try {
            Map<Object, Object> value = record.getValue();
            request = new OrderRequest(positive(value, "id"), positive(value, "userId"),
                    positive(value, "voucherId"), positive(value, "acceptedAt"));
        } catch (IllegalArgumentException e) {
            store.deadLetter(record.getId().getValue(), record.getValue().toString(), "MALFORMED_MESSAGE");
            return;
        }
        try {
            OrderRequest authority = transactions.find(request.getId());
            if (authority == null) { authority = store.find(request.getId()); }
            if (!request.equals(authority)) {
                store.deadLetter(record.getId().getValue(), record.getValue().toString(), "RESERVATION_MISMATCH");
                return;
            }
            transactions.process(request); // Returns through Spring proxy only after transaction commit.
            acknowledge(record);
        } catch (RuntimeException e) {
            log.warn("Order attempt failed; id={}, message={}", request.getId(), record.getId(), e);
            // Count per request, so re-enqueuing a reservation does not reset its retry budget.
            Long attempts = redis.opsForHash().increment(reservation(request.getId()), "attempts", 1);
            if (attempts != null && attempts >= properties.getMaxAttempts()) {
                // If DB is unavailable, this throws: leave the original message pending.
                transactions.fail(request, "RETRY_EXHAUSTED");
                // Durable failure/outbox commit precedes dead-letter + ACK.
                store.deadLetter(record.getId().getValue(), record.getValue().toString(), "RETRY_EXHAUSTED");
            } else {
                long exponent = Math.min(attempts == null ? 0 : attempts - 1, 16);
                long delay = Math.min(properties.getRetryMaxMillis(), properties.getRetryBaseMillis() * (1L << exponent));
                redis.opsForZSet().add(RETRY_DUE, record.getId().getValue(), System.currentTimeMillis() + delay);
            }
        }
    }

    private void acknowledge(MapRecord<String, Object, Object> record) {
        Long acked = redis.opsForStream().acknowledge(STREAM, GROUP, record.getId());
        if (acked == null) { throw new IllegalStateException("Missing acknowledgement result"); }
        // Zero is safe after another recovery worker has completed and acknowledged this same message.
        redis.opsForZSet().remove(RETRY_DUE, record.getId().getValue());
    }

    public void recoverPending() {
        PendingMessages pending = redis.opsForStream().pending(STREAM, GROUP,
                Range.closed(pendingCursor, "+"), 100);
        if (pending == null || pending.isEmpty()) { pendingCursor = "0-0"; return; }
        for (PendingMessage message : pending) {
            String messageId = message.getIdAsString();
            String[] parts = messageId.split("-");
            pendingCursor = parts[0] + "-" + (Long.parseLong(parts[1]) + 1);
            Double due = redis.opsForZSet().score(RETRY_DUE, messageId);
            if (due != null && due > System.currentTimeMillis()) { continue; }
            if (message.getElapsedTimeSinceLastDelivery().toMillis() < properties.getClaimIdleMillis()) { continue; }
            List<ByteRecord> claimed = redis.execute((RedisCallback<List<ByteRecord>>) connection ->
                    connection.xClaim(bytes(STREAM), GROUP, consumer,
                            Duration.ofMillis(properties.getClaimIdleMillis()), message.getId()));
            if (claimed != null) {
                for (ByteRecord raw : claimed) {
                    Map<Object, Object> fields = new LinkedHashMap<>();
                    raw.getValue().forEach((key, value) -> fields.put(new String(key, StandardCharsets.UTF_8),
                            new String(value, StandardCharsets.UTF_8)));
                    MapRecord<String, Object, Object> record = MapRecord.create(STREAM, fields).withId(raw.getId());
                    try { handle(record); }
                    catch (RuntimeException e) { log.error("Pending retry retained, message={}", record.getId(), e); }
                }
            }
        }
        if (pending.size() < 100) { pendingCursor = "0-0"; }
    }

    @Scheduled(fixedDelayString = "${seckill.maintenance-delay-millis:1000}")
    public void maintain() {
        safely("publish", maintenance::publishActivities);
        safely("pending", () -> { ensureGroup(); recoverPending(); });
        safely("expiry", maintenance::expireOrders);
        safely("outbox", maintenance::synchronizeResults);
        safely("reservations", maintenance::recoverReservations);
    }

    @Scheduled(fixedDelayString = "${seckill.audit-delay-millis:60000}")
    public void audit() { safely("audit", maintenance::audit); }

    private void safely(String step, Runnable action) {
        try { action.run(); }
        catch (RuntimeException e) { log.error("Seckill maintenance step failed: {}", step, e); }
    }

    private long positive(Map<Object, Object> row, String key) {
        Object value = row.get(key);
        if (value == null) { throw new IllegalArgumentException("Missing " + key); }
        long result = Long.parseLong(value.toString());
        if (result <= 0) { throw new IllegalArgumentException("Invalid " + key); }
        return result;
    }

    private byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    @PreDestroy
    public void stop() {
        running = false;
        executor.shutdownNow();
    }
}
