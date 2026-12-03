package com.hmdp.service.seckill;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Map;

@Component
public class SeckillRedisStore {
    // v2 uses a separate stream: legacy messages require reconciliation before migration.
    public static final String STREAM = "stream.orders.v2";
    public static final String GROUP = "orders-v2";
    public static final String DEAD = "stream.orders.v2.dead";
    public static final String PENDING = "seckill:v2:pending";
    public static final String RETRIES = "seckill:v2:retries";
    public static final String RETRY_DUE = "seckill:v2:retry-due";
    private static final DefaultRedisScript<String> ADMIT = script("seckill-admit.lua", String.class);
    private static final DefaultRedisScript<Long> PUBLISH = script("seckill-publish.lua", Long.class);
    private static final DefaultRedisScript<Long> FINISH = script("seckill-finish.lua", Long.class);
    private static final DefaultRedisScript<Long> REQUEUE = script("seckill-requeue.lua", Long.class);
    private static final DefaultRedisScript<Long> DEAD_LETTER = script("seckill-dead-letter.lua", Long.class);
    private final StringRedisTemplate redis;

    public SeckillRedisStore(StringRedisTemplate redis) { this.redis = redis; }

    public static String stock(long voucherId) { return "seckill:v2:stock:" + voucherId; }
    public static String activity(long voucherId) { return "seckill:v2:activity:" + voucherId; }
    public static String buyers(long voucherId) { return "seckill:v2:buyers:" + voucherId; }
    public static String reservation(long id) { return "seckill:v2:reservation:" + id; }

    public String admit(long voucherId, long userId, long id) {
        return redis.execute(ADMIT, Arrays.asList(stock(voucherId), activity(voucherId), buyers(voucherId),
                reservation(id), PENDING, STREAM), String.valueOf(voucherId), String.valueOf(userId), String.valueOf(id));
    }

    public void publish(long voucherId, int stock, long begin, long end) {
        publish(voucherId, stock, begin, end, "ACTIVE");
    }

    public void publish(long voucherId, int stock, long begin, long end, String state) {
        requireSuccess(redis.execute(PUBLISH, Arrays.asList(stock(voucherId), activity(voucherId), buyers(voucherId)),
                String.valueOf(stock), String.valueOf(begin), String.valueOf(end), state));
    }

    public OrderRequest find(long id) {
        Map<Object, Object> row = redis.opsForHash().entries(reservation(id));
        if (row.isEmpty()) { return null; }
        return new OrderRequest(Long.parseLong(row.get("id").toString()), Long.parseLong(row.get("userId").toString()),
                Long.parseLong(row.get("voucherId").toString()), Long.parseLong(row.get("acceptedAt").toString()));
    }

    public void finish(OrderRequest request, String state) {
        if (!Arrays.asList("SUCCESS", "FAILED", "CANCELLED").contains(state)) {
            throw new IllegalArgumentException("Not a terminal state");
        }
        requireSuccess(redis.execute(FINISH, Arrays.asList(stock(request.getVoucherId()), buyers(request.getVoucherId()),
                reservation(request.getId()), PENDING), String.valueOf(request.getId()), String.valueOf(request.getUserId()),
                String.valueOf(request.getVoucherId()), state));
    }

    public void requeue(long id, long idleMillis) {
        requireSuccess(redis.execute(REQUEUE, Arrays.asList(reservation(id), PENDING, STREAM),
                String.valueOf(id), String.valueOf(idleMillis)));
    }

    public void deadLetter(String messageId, String payload, String reason) {
        requireSuccess(redis.execute(DEAD_LETTER, Arrays.asList(STREAM, DEAD, RETRIES, RETRY_DUE),
                GROUP, messageId, payload, reason));
    }

    private static void requireSuccess(Long result) {
        if (!Long.valueOf(1).equals(result)) {
            throw new IllegalStateException("Redis state missing or inconsistent; reconciliation required");
        }
    }

    private static <T> DefaultRedisScript<T> script(String path, Class<T> resultType) {
        DefaultRedisScript<T> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(path));
        script.setResultType(resultType);
        return script;
    }
}
