package com.hmdp.service.seckill;

import com.hmdp.config.SeckillProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Database rows are a durable outbox; Redis failure never erases a pending synchronization. */
@Slf4j
@Component
public class SeckillMaintenance {
    private final JdbcTemplate jdbc;
    private final SeckillRedisStore store;
    private final OrderTransactionService transactions;
    private final StringRedisTemplate redis;
    private final SeckillProperties properties;
    private long publishCursor;
    private long syncCursor;

    public SeckillMaintenance(JdbcTemplate jdbc, SeckillRedisStore store, OrderTransactionService transactions,
                              StringRedisTemplate redis, SeckillProperties properties) {
        this.jdbc = jdbc;
        this.store = store;
        this.transactions = transactions;
        this.redis = redis;
        this.properties = properties;
    }

    public void publishActivities() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM tb_seckill_publish " +
                "WHERE redis_synced=0 AND voucher_id>? ORDER BY voucher_id LIMIT 100", publishCursor);
        if (rows.isEmpty()) { publishCursor = 0; return; }
        for (Map<String, Object> row : rows) {
            long voucherId = ((Number) row.get("voucher_id")).longValue();
            publishCursor = voucherId;
            try {
                store.publish(voucherId, ((Number) row.get("initial_stock")).intValue(),
                        ((Number) row.get("begin_at")).longValue(), ((Number) row.get("end_at")).longValue(),
                        row.get("activity_state").toString());
                jdbc.update("UPDATE tb_seckill_publish SET redis_synced=1 WHERE voucher_id=?", voucherId);
            } catch (RuntimeException e) {
                log.error("Activity publication pending, voucher={}", voucherId, e);
            }
        }
    }

    public synchronized void synchronizeResults() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM tb_seckill_request " +
                "WHERE redis_synced=0 AND state<>'PROCESSING' AND id>? ORDER BY id LIMIT 100", syncCursor);
        if (rows.isEmpty()) { syncCursor = 0; return; }
        for (Map<String, Object> row : rows) {
            long id = ((Number) row.get("id")).longValue();
            syncCursor = id;
            try {
                OrderRequest request = request(row);
                String state = row.get("state").toString();
                store.finish(request, state);
                // A concurrent cancellation must retain its own unsynchronized outbox state.
                jdbc.update("UPDATE tb_seckill_request SET redis_synced=1 WHERE id=? AND state=?", id, state);
            } catch (RuntimeException e) {
                log.error("Order result synchronization pending, order={}", id, e);
            }
        }
    }

    public void expireOrders() {
        List<OrderRequest> rows = jdbc.query("SELECT r.id,r.user_id,r.voucher_id,r.accepted_at " +
                        "FROM tb_seckill_request r JOIN tb_voucher_order o ON o.id=r.id " +
                        "WHERE r.state='SUCCESS' AND o.status=1 AND r.accepted_at<=? ORDER BY r.accepted_at LIMIT 100",
                (rs, n) -> new OrderRequest(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)),
                System.currentTimeMillis() - properties.getPaymentTimeoutMillis());
        for (OrderRequest request : rows) {
            try { transactions.cancel(request, true); }
            catch (RuntimeException e) { log.error("Order expiry pending, order={}", request.getId(), e); }
        }
    }

    public void recoverReservations() {
        Set<String> ids = redis.opsForZSet().rangeByScore(SeckillRedisStore.PENDING, 0,
                System.currentTimeMillis() - properties.getClaimIdleMillis(), 0, 100);
        if (ids == null) { return; }
        for (String id : ids) {
            try { store.requeue(Long.parseLong(id), properties.getClaimIdleMillis()); }
            catch (RuntimeException e) { log.error("Reservation recovery pending, order={}", id, e); }
        }
    }

    /** Audit only. Never overwrite Redis stock with DB stock while reservations are in flight. */
    public void audit() {
        List<Map<String, Object>> drift = jdbc.queryForList("SELECT p.voucher_id,p.initial_stock,s.stock," +
                "(SELECT COUNT(*) FROM tb_voucher_order o WHERE o.voucher_id=p.voucher_id AND o.status<>4) AS allocated " +
                "FROM tb_seckill_publish p JOIN tb_seckill_voucher s ON s.voucher_id=p.voucher_id " +
                "WHERE p.initial_stock<>s.stock+(SELECT COUNT(*) FROM tb_voucher_order o " +
                "WHERE o.voucher_id=p.voucher_id AND o.status<>4) LIMIT 100");
        if (!drift.isEmpty()) { log.error("SECKILL_STOCK_DRIFT {}", drift); }
        Long unsynced = jdbc.queryForObject("SELECT COUNT(*) FROM tb_seckill_request WHERE redis_synced=0 " +
                "AND update_time<DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 5 MINUTE)", Long.class);
        if (unsynced != null && unsynced > 0) { log.warn("SECKILL_SYNC_BACKLOG count={}", unsynced); }
    }

    private OrderRequest request(Map<String, Object> row) {
        return new OrderRequest(((Number) row.get("id")).longValue(), ((Number) row.get("user_id")).longValue(),
                ((Number) row.get("voucher_id")).longValue(), ((Number) row.get("accepted_at")).longValue());
    }
}
