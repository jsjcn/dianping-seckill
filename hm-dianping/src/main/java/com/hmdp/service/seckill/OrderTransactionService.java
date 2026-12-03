package com.hmdp.service.seckill;

import com.hmdp.config.SeckillProperties;
import com.hmdp.dto.SeckillResult;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

/** All order mutations serialize on the durable request row, including late deliveries. */
@Service
public class OrderTransactionService {
    private final JdbcTemplate jdbc;
    private final SeckillProperties properties;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.hmdp.support.PurchasePolicySnapshots policySnapshots;

    public OrderTransactionService(JdbcTemplate jdbc, SeckillProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    @Transactional(rollbackFor = Exception.class)
    public void process(OrderRequest request) {
        Map<String, Object> receipt = lockRequest(request);
        if (!"PROCESSING".equals(receipt.get("state"))) {
            return;
        }
        // Serializes same-voucher qualification checks; conditional UPDATE remains the stock guard.
        List<Long> vouchers = jdbc.queryForList(
                "SELECT voucher_id FROM tb_seckill_voucher WHERE voucher_id=? FOR UPDATE",
                Long.class, request.getVoucherId());
        if (vouchers.isEmpty()) {
            finish(request.getId(), "FAILED", "VOUCHER_NOT_FOUND");
            return;
        }
        List<Long> existing = jdbc.queryForList(
                "SELECT id FROM tb_voucher_order WHERE user_id=? AND voucher_id=? FOR UPDATE",
                Long.class, request.getUserId(), request.getVoucherId());
        if (!existing.isEmpty()) {
            finish(request.getId(), "FAILED", "ALREADY_PURCHASED");
            return;
        }
        // Expired accepted requests are terminal, so a delayed message cannot create an order later.
        if (System.currentTimeMillis() - request.getAcceptedAt() >= properties.getPaymentTimeoutMillis()) {
            finish(request.getId(), "FAILED", "REQUEST_EXPIRED");
            return;
        }
        int changed = jdbc.update("UPDATE tb_seckill_voucher SET stock=stock-1 " +
                "WHERE voucher_id=? AND stock>0", request.getVoucherId());
        if (changed != 1) {
            finish(request.getId(), "FAILED", "OUT_OF_STOCK");
            return;
        }
        int inserted = jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status) VALUES(?,?,?,1)",
                request.getId(), request.getUserId(), request.getVoucherId());
        if (inserted != 1) {
            throw new IllegalStateException("Order insert did not affect exactly one row");
        }
        if (policySnapshots != null) { policySnapshots.capture(request); }
        finish(request.getId(), "SUCCESS", null);
    }

    /** One bounded, same-activity transaction. Stock and all results commit or roll back together. */
    @Transactional(rollbackFor = Exception.class)
    public void processBatch(List<OrderRequest> input) {
        if (input.isEmpty()) { return; }
        if (input.size() > 64) { throw new IllegalArgumentException("Batch exceeds hard limit 64"); }
        long voucher = input.get(0).getVoucherId();
        Map<Long, OrderRequest> unique = new TreeMap<>();
        for (OrderRequest r : input) {
            if (r.getVoucherId() != voucher) { throw new IllegalArgumentException("Mixed activities"); }
            OrderRequest previous = unique.putIfAbsent(r.getId(), r);
            if (previous != null && !previous.equals(r)) { throw new IllegalArgumentException("Conflicting identity"); }
        }
        List<OrderRequest> requests = new ArrayList<>(unique.values());
        List<Object> args = new ArrayList<>();
        for (OrderRequest r : requests) {
            Collections.addAll(args, r.getId(), r.getUserId(), r.getVoucherId(), r.getAcceptedAt());
        }
        jdbc.update("INSERT INTO tb_seckill_request(id,user_id,voucher_id,accepted_at,state,redis_synced) VALUES "
                + String.join(",", Collections.nCopies(requests.size(), "(?,?,?,?,'PROCESSING',0)"))
                + " ON DUPLICATE KEY UPDATE id=id", args.toArray());
        List<Object> ids = requests.stream().map(r -> (Object) r.getId()).collect(Collectors.toList());
        Map<Long, Map<String, Object>> receipts = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT * FROM tb_seckill_request WHERE id IN ("
                + placeholders(ids.size()) + ") ORDER BY id FOR UPDATE", ids.toArray())) {
            receipts.put(((Number) row.get("id")).longValue(), row);
        }
        List<OrderRequest> pending = new ArrayList<>();
        for (OrderRequest r : requests) {
            Map<String, Object> row = receipts.get(r.getId());
            if (((Number) row.get("user_id")).longValue() != r.getUserId()
                    || ((Number) row.get("voucher_id")).longValue() != voucher
                    || ((Number) row.get("accepted_at")).longValue() != r.getAcceptedAt()) {
                throw new IllegalStateException("Request identity mismatch");
            }
            if ("PROCESSING".equals(row.get("state"))) { pending.add(r); }
        }
        if (pending.isEmpty()) { return; }
        // Same ordering as process(): request rows before the activity row. Deadlocks roll back safely.
        List<Integer> stocks = jdbc.queryForList("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=? FOR UPDATE",
                Integer.class, voucher);
        Map<String, List<Long>> failed = new LinkedHashMap<>();
        List<OrderRequest> winners = new ArrayList<>();
        Set<Long> purchased = new HashSet<>();
        if (!stocks.isEmpty()) {
            List<Object> users = pending.stream().map(r -> (Object) r.getUserId()).distinct().collect(Collectors.toList());
            List<Object> query = new ArrayList<>(); query.add(voucher); query.addAll(users);
            purchased.addAll(jdbc.queryForList("SELECT user_id FROM tb_voucher_order WHERE voucher_id=? AND user_id IN ("
                    + placeholders(users.size()) + ") FOR UPDATE", Long.class, query.toArray()));
        }
        int available = stocks.isEmpty() ? 0 : stocks.get(0);
        long now = System.currentTimeMillis();
        for (OrderRequest r : pending) {
            String reason = null;
            if (stocks.isEmpty()) { reason = "VOUCHER_NOT_FOUND"; }
            else if (purchased.contains(r.getUserId())) { reason = "ALREADY_PURCHASED"; }
            else if (now - r.getAcceptedAt() >= properties.getPaymentTimeoutMillis()) { reason = "REQUEST_EXPIRED"; }
            else if (winners.size() >= available) { reason = "OUT_OF_STOCK"; }
            if (reason != null) { failed.computeIfAbsent(reason, k -> new ArrayList<>()).add(r.getId()); }
            else { winners.add(r); purchased.add(r.getUserId()); }
        }
        if (!winners.isEmpty()) {
            if (jdbc.update("UPDATE tb_seckill_voucher SET stock=stock-? WHERE voucher_id=? AND stock>=?",
                    winners.size(), voucher, winners.size()) != 1) {
                throw new IllegalStateException("Conditional stock update failed");
            }
            List<Object> values = new ArrayList<>();
            for (OrderRequest r : winners) { Collections.addAll(values, r.getId(), r.getUserId(), voucher); }
            int inserted = jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status) VALUES "
                    + String.join(",", Collections.nCopies(winners.size(), "(?,?,?,1)")), values.toArray());
            if (inserted != winners.size()) { throw new IllegalStateException("Incomplete order batch"); }
            if (policySnapshots != null) { for (OrderRequest winner : winners) { policySnapshots.capture(winner); } }
            finishBatch(winners.stream().map(OrderRequest::getId).collect(Collectors.toList()), "SUCCESS", null);
        }
        failed.forEach((reason, rejected) -> finishBatch(rejected, "FAILED", reason));
    }

    private String placeholders(int count) { return String.join(",", Collections.nCopies(count, "?")); }

    private void finishBatch(List<Long> ids, String state, String reason) {
        List<Object> values = new ArrayList<>();
        Collections.addAll(values, state, reason); values.addAll(ids);
        int changed = jdbc.update("UPDATE tb_seckill_request SET state=?,reason=?,redis_synced=0,"
                + "update_time=CURRENT_TIMESTAMP WHERE state='PROCESSING' AND id IN ("
                + placeholders(ids.size()) + ")", values.toArray());
        if (changed != ids.size()) { throw new IllegalStateException("Incomplete receipt batch"); }
    }

    /** A retry limit is a durable terminal decision, never an unconditional Redis refund. */
    @Transactional(rollbackFor = Exception.class)
    public void fail(OrderRequest request, String reason) {
        Map<String, Object> receipt = lockRequest(request);
        if ("PROCESSING".equals(receipt.get("state"))) {
            finish(request.getId(), "FAILED", reason);
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void cancel(OrderRequest request, boolean expiredOnly) {
        String result = cancelWithOutcome(request, expiredOnly);
        if (!expiredOnly && "NOT_UNPAID".equals(result)) {
            throw new IllegalStateException("只有未支付订单可以取消");
        }
    }

    /** A typed rejection can be persisted with the support operation in the same transaction. */
    @Transactional(rollbackFor = Exception.class)
    public String cancelWithOutcome(OrderRequest request, boolean expiredOnly) {
        Map<String, Object> receipt = lockRequest(request);
        if (expiredOnly && System.currentTimeMillis() - request.getAcceptedAt() < properties.getPaymentTimeoutMillis()) {
            return "NOT_EXPIRED";
        }
        String state = receipt.get("state").toString();
        if ("FAILED".equals(state) || "CANCELLED".equals(state)) {
            return "CANCELLED".equals(state) ? "ALREADY_CANCELLED" : "ORDER_FAILED";
        }
        if ("PROCESSING".equals(state)) {
            finish(request.getId(), "CANCELLED", "CANCELLED_BEFORE_CREATION");
            return "CANCELLED_BEFORE_CREATION";
        }
        int changed = jdbc.update("UPDATE tb_voucher_order SET status=4 " +
                "WHERE id=? AND user_id=? AND status=1", request.getId(), request.getUserId());
        if (changed == 1) {
            if (jdbc.update("UPDATE tb_seckill_voucher SET stock=stock+1 WHERE voucher_id=?",
                    request.getVoucherId()) != 1) {
                throw new IllegalStateException("Missing voucher during cancellation");
            }
            finish(request.getId(), "CANCELLED", expiredOnly ? "PAYMENT_TIMEOUT" : "USER_CANCELLED");
            return "CANCELLED";
        }
        return "NOT_UNPAID";
    }

    /** Internal hook only; call after a payment provider has authenticated and verified payment. */
    @Transactional(rollbackFor = Exception.class)
    public boolean confirmPayment(OrderRequest request) {
        Map<String, Object> receipt = lockRequest(request);
        if (!"SUCCESS".equals(receipt.get("state"))) {
            return false;
        }
        if (Integer.valueOf(2).equals(jdbc.queryForObject(
                "SELECT status FROM tb_voucher_order WHERE id=?", Integer.class, request.getId()))) {
            return true;
        }
        if (System.currentTimeMillis() - request.getAcceptedAt() >= properties.getPaymentTimeoutMillis()) {
            return false; // Caller must refund a verified late payment, not resurrect a cancelled order.
        }
        int changed = jdbc.update("UPDATE tb_voucher_order SET status=2,pay_time=CURRENT_TIMESTAMP " +
                "WHERE id=? AND status=1", request.getId());
        return changed == 1 || Integer.valueOf(2).equals(jdbc.queryForObject(
                "SELECT status FROM tb_voucher_order WHERE id=?", Integer.class, request.getId()));
    }

    private Map<String, Object> lockRequest(OrderRequest request) {
        jdbc.update("INSERT INTO tb_seckill_request(id,user_id,voucher_id,accepted_at,state,redis_synced) " +
                        "VALUES(?,?,?,?,'PROCESSING',0) ON DUPLICATE KEY UPDATE id=id",
                request.getId(), request.getUserId(), request.getVoucherId(), request.getAcceptedAt());
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM tb_seckill_request WHERE id=? FOR UPDATE", request.getId());
        if (((Number) row.get("user_id")).longValue() != request.getUserId()
                || ((Number) row.get("voucher_id")).longValue() != request.getVoucherId()
                || ((Number) row.get("accepted_at")).longValue() != request.getAcceptedAt()) {
            throw new IllegalStateException("Request identity mismatch");
        }
        return row;
    }

    private void finish(long id, String state, String reason) {
        jdbc.update("UPDATE tb_seckill_request SET state=?,reason=?,redis_synced=0," +
                "update_time=CURRENT_TIMESTAMP WHERE id=?", state, reason, id);
    }

    public OrderRequest find(long id) {
        List<OrderRequest> rows = jdbc.query("SELECT id,user_id,voucher_id,accepted_at FROM tb_seckill_request WHERE id=?",
                (rs, n) -> new OrderRequest(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public SeckillResult result(long id, long userId) {
        List<SeckillResult> rows = jdbc.query("SELECT r.id,r.state,r.reason,o.status FROM tb_seckill_request r " +
                        "LEFT JOIN tb_voucher_order o ON o.id=r.id WHERE r.id=? AND r.user_id=?",
                (rs, n) -> {
                    int status = rs.getInt("status");
                    Integer nullableStatus = rs.wasNull() ? null : status;
                    return new SeckillResult(rs.getString("id"), rs.getString("state"),
                            nullableStatus, rs.getString("reason"));
                }, id, userId);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
