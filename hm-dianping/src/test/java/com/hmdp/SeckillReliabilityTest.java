package com.hmdp;

import com.hmdp.config.SeckillProperties;
import com.hmdp.dto.SeckillResult;
import com.hmdp.dto.UserDTO;
import com.hmdp.service.impl.VoucherOrderServiceImpl;
import com.hmdp.service.seckill.*;
import com.hmdp.utils.RedisIdWorker;
import com.hmdp.utils.UserHolder;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.util.*;
import java.util.concurrent.*;

import static com.hmdp.service.seckill.SeckillRedisStore.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Explicit opt-in; uses ONLY the disposable local containers documented in docs/seckill-reliability.md. */
@EnabledIfSystemProperty(named = "seckill.integration", matches = "true")
class SeckillReliabilityTest {
    private static AnnotationConfigApplicationContext context;
    private static JdbcTemplate jdbc;
    private static StringRedisTemplate redis;
    private static SeckillRedisStore store;
    private static OrderTransactionService tx;
    private static SeckillProperties properties;
    private SeckillMaintenance maintenance;
    private SeckillOrderWorker worker;

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Config {
        @Bean DataSource dataSource() {
            return new DriverManagerDataSource("jdbc:mysql://127.0.0.1:13316/hmdp_seckill_test" +
                    "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai&characterEncoding=utf8",
                    "root", "hmdp_test_only");
        }
        @Bean JdbcTemplate jdbcTemplate(DataSource source) { return new JdbcTemplate(source); }
        @Bean PlatformTransactionManager transactionManager(DataSource source) { return new DataSourceTransactionManager(source); }
        @Bean SeckillProperties properties() {
            return new SeckillProperties();
        }
        @Bean OrderTransactionService transactions(JdbcTemplate jdbc, SeckillProperties p) { return new OrderTransactionService(jdbc, p); }
        @Bean(destroyMethod = "destroy") LettuceConnectionFactory redisConnectionFactory() {
            RedisStandaloneConfiguration c = new RedisStandaloneConfiguration("127.0.0.1", 16389);
            c.setDatabase(15);
            return new LettuceConnectionFactory(c);
        }
        @Bean StringRedisTemplate redisTemplate(LettuceConnectionFactory factory) { return new StringRedisTemplate(factory); }
        @Bean SeckillRedisStore store(StringRedisTemplate redis) { return new SeckillRedisStore(redis); }
    }

    @BeforeAll static void connect() {
        context = new AnnotationConfigApplicationContext(Config.class);
        jdbc = context.getBean(JdbcTemplate.class);
        redis = context.getBean(StringRedisTemplate.class);
        store = context.getBean(SeckillRedisStore.class);
        tx = context.getBean(OrderTransactionService.class);
        properties = context.getBean(SeckillProperties.class);
        assertEquals("hmdp_seckill_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
        jdbc.execute("DROP TABLE IF EXISTS tb_seckill_request");
        jdbc.execute("DROP TABLE IF EXISTS tb_seckill_publish");
        jdbc.execute("DROP TABLE IF EXISTS tb_voucher_order");
        jdbc.execute("DROP TABLE IF EXISTS tb_seckill_voucher");
        new ResourceDatabasePopulator(new ClassPathResource("seckill-base.sql"),
                new ClassPathResource("db/migration/V2__reliable_seckill.sql"))
                .execute(context.getBean(DataSource.class));
    }

    @AfterAll static void close() { if (context != null) { context.close(); } }

    @BeforeEach void reset() {
        jdbc.execute("DROP TRIGGER IF EXISTS fail_order_insert");
        jdbc.update("DELETE FROM tb_voucher_order");
        jdbc.update("DELETE FROM tb_seckill_request");
        jdbc.update("DELETE FROM tb_seckill_publish");
        jdbc.update("DELETE FROM tb_seckill_voucher");
        redis.execute((RedisCallback<Object>) c -> { c.flushDb(); return null; });
        properties.setPaymentTimeoutMillis(900000);
        properties.setMicrobatchEnabled(false);
        properties.setCompletionFlushEnabled(false);
        properties.setClaimIdleMillis(1);
        properties.setMaxAttempts(2);
        maintenance = new SeckillMaintenance(jdbc, store, tx, redis, properties);
        worker = new SeckillOrderWorker(redis, store, tx, maintenance, properties, jdbc);
        worker.ensureGroup();
    }

    @AfterEach void stop() { worker.stop(); UserHolder.removeUser(); }

    @Test void microbatchDeduplicatesUsersAndRedelivery() {
        activity(1, 10);
        long now = System.currentTimeMillis();
        List<OrderRequest> batch = Arrays.asList(new OrderRequest(101,1,1,now),
                new OrderRequest(102,1,1,now), new OrderRequest(103,2,1,now));
        tx.processBatch(batch);
        tx.processBatch(batch);
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order", Integer.class));
        assertEquals(8, jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=1", Integer.class));
        assertEquals("ALREADY_PURCHASED", tx.result(102,1).getReason());
    }

    @Test void microbatchUsesLastStockWithoutRejectingWholeBatch() {
        activity(1, 2);
        long now = System.currentTimeMillis();
        tx.processBatch(Arrays.asList(new OrderRequest(101,1,1,now),new OrderRequest(102,2,1,now),new OrderRequest(103,3,1,now)));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=1", Integer.class));
        assertEquals("OUT_OF_STOCK", tx.result(103,3).getReason());
    }

    @Test void microbatchInsertFailureRollsBackStockAndEveryReceipt() {
        activity(1, 10);
        jdbc.execute("CREATE TRIGGER fail_order_insert BEFORE INSERT ON tb_voucher_order FOR EACH ROW "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='injected failure'");
        long now = System.currentTimeMillis();
        List<OrderRequest> batch = Arrays.asList(new OrderRequest(101,1,1,now),new OrderRequest(102,2,1,now));
        assertThrows(RuntimeException.class, () -> tx.processBatch(batch));
        assertEquals(10, jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=1", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_seckill_request", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order", Integer.class));
        jdbc.execute("DROP TRIGGER fail_order_insert");
        tx.processBatch(batch);
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order", Integer.class));
    }

    @Test void microbatchNeverResurrectsCancelledOrExpiredRequests() {
        activity(1,10);
        long now = System.currentTimeMillis();
        OrderRequest cancelled = new OrderRequest(101,1,1,now);
        tx.cancel(cancelled,false);
        tx.processBatch(Arrays.asList(cancelled,new OrderRequest(102,2,1,now-1000000),new OrderRequest(103,3,1,now)));
        assertEquals("CANCELLED", tx.result(101,1).getState());
        assertEquals("REQUEST_EXPIRED", tx.result(102,2).getReason());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order", Integer.class));
    }

    @Test void microbatchConcurrentDuplicateUsersRemainUnique() throws Exception {
        activity(1,100);
        long now = System.currentTimeMillis();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int group=0;group<4;group++) {
                final int index=group;
                tasks.add(() -> {
                    List<OrderRequest> batch = new ArrayList<>();
                    for (int user=1;user<=16;user++) { batch.add(new OrderRequest(1000+index*100+user,user,1,now)); }
                    tx.processBatch(batch); return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(tasks)) { f.get(20,TimeUnit.SECONDS); }
        } finally { pool.shutdownNow(); }
        assertEquals(16,jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order",Integer.class));
        assertEquals(84,jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=1",Integer.class));
        assertEquals(48,jdbc.queryForObject("SELECT COUNT(*) FROM tb_seckill_request WHERE reason='ALREADY_PURCHASED'",Integer.class));
    }

    @Test void microbatchWorkerCommitsAndRecoversResultOutbox() {
        activity(1,20);
        properties.setMicrobatchEnabled(true);
        try {
            for(int user=1;user<=16;user++) { store.admit(1,user,1000+user); }
            worker.readOnce();
            assertEquals(16,jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order",Integer.class));
            assertEquals(0L,redis.opsForStream().pending(STREAM,GROUP).getTotalPendingMessages());
            maintenance.synchronizeResults();
            assertEquals(0L,redis.opsForZSet().zCard(PENDING));
        } finally { properties.setMicrobatchEnabled(false); }
    }

    @Test void microbatchPoisonRecordFallsBackWithoutLosingOtherOrders() {
        activity(1,20);
        properties.setMicrobatchEnabled(true);
        jdbc.execute("CREATE TRIGGER fail_order_insert BEFORE INSERT ON tb_voucher_order FOR EACH ROW BEGIN "
                + "IF NEW.user_id=2 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='poison'; END IF; END");
        try {
            for(int user=1;user<=3;user++) { store.admit(1,user,1000+user); }
            worker.readOnce();
            assertEquals(2,countOrders());
            assertEquals(18,dbStock());
            assertEquals(1,pending());
            jdbc.execute("DROP TRIGGER fail_order_insert");
            redis.opsForZSet().removeRange(RETRY_DUE,0,-1);
            worker.recoverPending();
            assertEquals(3,countOrders());
            assertEquals(17,dbStock());
        } finally { properties.setMicrobatchEnabled(false); }
    }

    @Test void microbatchIdentityConflictCannotChangeExistingReceipt() {
        activity(1,10);
        long now=System.currentTimeMillis();
        tx.process(new OrderRequest(101,1,1,now));
        assertThrows(RuntimeException.class, () -> tx.processBatch(Arrays.asList(
                new OrderRequest(101,2,1,now),new OrderRequest(102,3,1,now))));
        assertEquals(1,countOrders()); assertEquals(9,dbStock());
        assertNull(tx.find(102));
    }

    @Test void microbatchAndCancellationRaceConservesStock() throws Exception {
        activity(1,100);
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try {
            for(int round=0;round<12;round++) {
                long now=System.currentTimeMillis();
                OrderRequest a=new OrderRequest(1000+round*2,1000+round*2,1,now);
                OrderRequest b=new OrderRequest(1001+round*2,1001+round*2,1,now);
                CountDownLatch start=new CountDownLatch(1);
                Future<?> create=pool.submit(() -> { try { start.await(); } catch(InterruptedException e) { throw new RuntimeException(e); }
                    tx.processBatch(Arrays.asList(a,b)); });
                Future<?> cancel=pool.submit(() -> { try { start.await(); } catch(InterruptedException e) { throw new RuntimeException(e); }
                    tx.cancel(a,false); });
                start.countDown(); create.get(10,TimeUnit.SECONDS); cancel.get(10,TimeUnit.SECONDS);
                tx.processBatch(Arrays.asList(a,b));
                assertEquals("CANCELLED",tx.result(a.getId(),a.getUserId()).getState());
            }
        } finally { pool.shutdownNow(); }
        assertEquals(12,jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order WHERE status=1",Integer.class));
        assertEquals(88,dbStock());
    }

    @Test void batchFlushFailureKeepsPendingUntilDurableOutboxRecovery() {
        activity(1, 100);
        properties.setCompletionFlushEnabled(true);
        for (int i = 1; i <= 8; i++) { store.admit(1, i, 100+i); }
        SeckillRedisStore unavailable = mock(SeckillRedisStore.class);
        doThrow(new IllegalStateException("injected synchronization outage")).when(unavailable).finish(any(), anyString());
        SeckillMaintenance failed = new SeckillMaintenance(jdbc, unavailable, tx, redis, properties);
        SeckillOrderWorker consumer = new SeckillOrderWorker(redis, store, tx, failed, properties, jdbc);
        try {
            consumer.readOnce();
            assertEquals(8, countOrders());
            assertEquals(0, pending()); // DB commit is sufficient for ACK; durable outbox survives.
            assertEquals(8L, redis.opsForZSet().zCard(PENDING));
            maintenance.synchronizeResults();
            assertEquals(0L, redis.opsForZSet().zCard(PENDING));
            assertEquals("ACCEPTED|109", store.admit(1, 9, 109));
        } finally { consumer.stop(); }
    }

    @Test void concurrentAdmissionAndDuplicateMessagesNeverOversell() throws Exception {
        activity(1, 100);
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Callable<String>> calls = new ArrayList<>();
            for (int i = 1; i <= 200; i++) {
                final int user = i;
                calls.add(() -> store.admit(1, user, 10000 + user));
                calls.add(() -> store.admit(1, user, 20000 + user));
            }
            Set<String> accepted = new HashSet<>();
            for (Future<String> f : pool.invokeAll(calls)) {
                String result = f.get();
                if (result.startsWith("ACCEPTED|")) { accepted.add(result); }
                else { assertEquals("SOLD_OUT", result); }
            }
            assertEquals(100, accepted.size());
            for (int i = 0; i < 5; i++) { worker.readOnce(); }
            for (String acceptedId : accepted) {
                OrderRequest request = store.find(Long.parseLong(acceptedId.split("\\|")[1]));
                tx.process(request); // redelivery after a committed order
            }
            assertEquals(100, countOrders());
            assertEquals(0, dbStock());
            assertEquals("0", redis.opsForValue().get(stock(1)));
            assertEquals(0, pending());
            maintenance.synchronizeResults();
            assertEquals(0L, redis.opsForZSet().zCard(PENDING));
            maintenance.audit();
        } finally { pool.shutdownNow(); }
    }

    @Test void orderInsertFailureRollsBackStockAndReceipt() {
        activity(1, 10);
        OrderRequest request = admit(101, 1);
        jdbc.execute("CREATE TRIGGER fail_order_insert BEFORE INSERT ON tb_voucher_order FOR EACH ROW " +
                "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='injected order insert failure'");
        assertThrows(RuntimeException.class, () -> tx.process(request));
        assertEquals(10, dbStock());
        assertEquals(0, countOrders());
        assertNull(tx.find(101));
        jdbc.execute("DROP TRIGGER fail_order_insert");
        tx.process(request);
        tx.process(request);
        assertEquals(9, dbStock());
        assertEquals(1, countOrders());
    }

    @Test void committedOrderBeforeAckIsRecoveredByAnotherConsumer() throws Exception {
        activity(1, 10);
        OrderRequest request = admit(101, 1);
        readAsCrashedConsumer();
        tx.process(request);
        assertEquals(1, pending());
        Thread.sleep(10);
        worker.recoverPending();
        assertEquals(0, pending());
        assertEquals(9, dbStock());
        assertEquals(1, countOrders());
    }

    @Test void cancellationBeforeDeliveryFencesLateMessageAndReleasesOnlyOnce() {
        activity(1, 10);
        OrderRequest request = admit(101, 1);
        tx.cancel(request, false);
        tx.process(request);
        tx.cancel(request, false);
        maintenance.synchronizeResults();
        store.finish(request, "CANCELLED");
        store.finish(request, "SUCCESS"); // delayed outbox attempt
        assertEquals(10, dbStock());
        assertEquals("10", redis.opsForValue().get(stock(1)));
        assertEquals("CANCELLED", redis.opsForHash().get(reservation(101), "state"));
        assertEquals(0, countOrders());
        assertEquals("ACCEPTED|101", store.admit(1, 1, 102));
    }

    @Test void cancellationAfterCommitRestoresBothInventoriesOnlyOnce() {
        activity(1, 10);
        OrderRequest request = admit(101, 1);
        tx.process(request);
        maintenance.synchronizeResults();
        tx.cancel(request, false);
        tx.cancel(request, false);
        maintenance.synchronizeResults(); // cursor resets
        maintenance.synchronizeResults();
        store.finish(request, "CANCELLED");
        assertEquals(10, dbStock());
        assertEquals("10", redis.opsForValue().get(stock(1)));
        assertEquals(4, jdbc.queryForObject("SELECT status FROM tb_voucher_order WHERE id=101", Integer.class));
    }

    @Test void paymentAndCancellationRaceHasOnlyOneWinner() throws Exception {
        activity(1, 10);
        OrderRequest request = admit(101, 1);
        tx.process(request);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Boolean> paid = pool.submit(() -> { start.await(); return tx.confirmPayment(request); });
            Future<?> cancelled = pool.submit(() -> {
                start.await();
                try { tx.cancel(request, false); } catch (IllegalStateException expected) { /* paid won */ }
                return null;
            });
            start.countDown();
            boolean paymentWon = paid.get();
            cancelled.get();
            assertEquals(paymentWon ? 2 : 4, jdbc.queryForObject("SELECT status FROM tb_voucher_order WHERE id=101", Integer.class));
            assertEquals(paymentWon ? 9 : 10, dbStock());
            if (paymentWon) { assertTrue(tx.confirmPayment(request)); }
        } finally { pool.shutdownNow(); }
    }

    @Test void expiredUnpaidOrderIsCancelled() throws Exception {
        activity(1, 10);
        OrderRequest request = admit(101, 1);
        tx.process(request);
        properties.setPaymentTimeoutMillis(1);
        Thread.sleep(10);
        maintenance.expireOrders();
        maintenance.synchronizeResults();
        assertEquals("CANCELLED", tx.result(101, 1).getState());
        assertEquals(10, dbStock());
        assertEquals("10", redis.opsForValue().get(stock(1)));
        assertFalse(tx.confirmPayment(request));
    }

    @Test void activityValidationAndRetryReturnOriginalOrder() {
        assertEquals("UNAVAILABLE", store.admit(1, 1, 101));
        activity(1, 1);
        redis.opsForHash().put(SeckillRedisStore.activity(1), "begin", String.valueOf(System.currentTimeMillis() + 60000));
        assertEquals("NOT_STARTED", store.admit(1, 1, 101));
        redis.opsForHash().put(SeckillRedisStore.activity(1), "begin", "1");
        admit(101, 1);
        assertEquals("ACCEPTED|101", store.admit(1, 1, 102));
        assertEquals("SOLD_OUT", store.admit(1, 2, 103));
        redis.opsForHash().put(SeckillRedisStore.activity(1), "end", "1");
        assertEquals("ENDED", store.admit(1, 2, 104));
        assertEquals("ACCEPTED|101", store.admit(1, 1, 105));
    }

    @Test void wrongStreamTypeCannotConsumeInventory() {
        activity(1, 10);
        redis.delete(STREAM);
        redis.opsForValue().set(STREAM, "wrong-type");
        assertEquals("UNAVAILABLE", store.admit(1, 1, 101));
        assertEquals("10", redis.opsForValue().get(stock(1)));
        assertFalse(redis.hasKey(reservation(101)));
    }

    @Test void publicationRetryDoesNotResetInventoryAndMissingStockFailsClosed() {
        activity(1, 10);
        admit(101, 1);
        store.publish(1, 10, 1, Long.MAX_VALUE);
        assertEquals("9", redis.opsForValue().get(stock(1)));
        redis.delete(stock(1));
        assertThrows(IllegalStateException.class, () -> store.publish(1, 10, 1, Long.MAX_VALUE));
        assertEquals("UNAVAILABLE", store.admit(1, 2, 102));
    }

    @Test void lostStreamEntryIsRebuiltFromReservation() throws Exception {
        activity(1, 10);
        admit(101, 1);
        List<MapRecord<String, Object, Object>> entries = redis.opsForStream().range(STREAM, Range.unbounded());
        redis.opsForStream().delete(STREAM, entries.get(0).getId());
        Thread.sleep(10);
        maintenance.recoverReservations();
        worker.readOnce();
        assertEquals(1, countOrders());
        assertEquals(9, dbStock());
    }

    @Test void poisonMessageIsQuarantinedWithoutBlockingGoodMessage() {
        activity(1, 10);
        redis.opsForStream().add(STREAM, Collections.singletonMap("id", "broken"));
        admit(101, 1);
        worker.readOnce();
        assertEquals(1L, redis.opsForStream().size(DEAD));
        assertEquals(0, pending());
        assertEquals(1, countOrders());
    }

    @Test void retryExhaustionCommitsFailureBeforeAckAndPreventsLateCreation() {
        activity(1, 10);
        OrderRequest request = admit(101, 1);
        MapRecord<String, Object, Object> record = readAsCrashedConsumer();
        OrderTransactionService broken = mock(OrderTransactionService.class);
        when(broken.find(anyLong())).thenReturn(null);
        doThrow(new IllegalStateException("temporary write failure")).when(broken).process(any());
        doAnswer(invocation -> { tx.fail(invocation.getArgument(0), invocation.getArgument(1)); return null; })
                .when(broken).fail(any(), anyString());
        SeckillOrderWorker failing = new SeckillOrderWorker(redis, store, broken, maintenance, properties, jdbc);
        try {
            failing.handle(record);
            assertEquals(1, pending());
            assertNotNull(redis.opsForZSet().score(RETRY_DUE, record.getId().getValue()));
            failing.handle(record);
            assertEquals(0, pending());
            assertEquals("FAILED", tx.result(101, 1).getState());
            tx.process(request);
            maintenance.synchronizeResults();
            assertEquals(0, countOrders());
            assertEquals(10, dbStock());
            assertEquals("10", redis.opsForValue().get(stock(1)));
            assertEquals(1L, redis.opsForStream().size(DEAD));
            store.deadLetter(record.getId().getValue(), "again", "again");
            assertEquals(1L, redis.opsForStream().size(DEAD));
        } finally { failing.stop(); }
    }

    @Test void databaseOutageAtRetryLimitCannotAcknowledgeMessage() {
        activity(1, 10);
        admit(101, 1);
        MapRecord<String, Object, Object> record = readAsCrashedConsumer();
        OrderTransactionService offline = mock(OrderTransactionService.class);
        when(offline.find(anyLong())).thenThrow(new IllegalStateException("database offline"));
        doThrow(new IllegalStateException("database offline")).when(offline).fail(any(), anyString());
        properties.setMaxAttempts(1);
        SeckillOrderWorker failing = new SeckillOrderWorker(redis, store, offline, maintenance, properties, jdbc);
        try {
            assertThrows(RuntimeException.class, () -> failing.handle(record));
            assertEquals(1, pending());
            assertEquals("9", redis.opsForValue().get(stock(1)));
            worker.handle(record);
            assertEquals(0, pending());
            assertEquals(1, countOrders());
        } finally { failing.stop(); }
    }

    @Test void failedRedisCompensationRemainsInDurableOutbox() {
        activity(1, 10);
        OrderRequest request = admit(101, 1);
        tx.fail(request, "TEST_FAILURE");
        redis.delete(stock(1));
        maintenance.synchronizeResults();
        assertEquals(0, jdbc.queryForObject("SELECT redis_synced FROM tb_seckill_request WHERE id=101", Integer.class));
        redis.opsForValue().set(stock(1), "9"); // simulate operator repairing the missing value
        maintenance.synchronizeResults();
        maintenance.synchronizeResults();
        assertEquals("10", redis.opsForValue().get(stock(1)));
        assertEquals(1, jdbc.queryForObject("SELECT redis_synced FROM tb_seckill_request WHERE id=101", Integer.class));
    }

    @Test void databaseUniquenessAndApiOwnershipAreEnforced() {
        activity(1, 10);
        OrderRequest request = admit(101, 1);
        tx.process(request);
        assertThrows(RuntimeException.class, () -> jdbc.update(
                "INSERT INTO tb_voucher_order(id,user_id,voucher_id) VALUES(102,1,1)"));
        VoucherOrderServiceImpl api = new VoucherOrderServiceImpl(mock(RedisIdWorker.class), store, tx);
        UserDTO owner = new UserDTO(); owner.setId(1L); UserHolder.saveUser(owner);
        SeckillResult result = (SeckillResult) api.queryResult(101L).getData();
        assertEquals("SUCCESS", result.getState());
        assertEquals(1, result.getOrderStatus());
        UserDTO stranger = new UserDTO(); stranger.setId(2L); UserHolder.saveUser(stranger);
        assertFalse(api.queryResult(101L).getSuccess());
        assertFalse(api.cancelOrder(101L).getSuccess());
        assertEquals(9, dbStock());
    }

    @Test void concurrentDatabaseWritersStillRespectStockWithoutRedisPrefilter() throws Exception {
        activity(1, 10);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Void>> work = new ArrayList<>();
            for (int i = 1; i <= 30; i++) {
                OrderRequest request = new OrderRequest(1000 + i, i, 1, System.currentTimeMillis());
                work.add(() -> { tx.process(request); return null; });
            }
            for (Future<Void> result : pool.invokeAll(work)) { result.get(); }
            assertEquals(10, countOrders());
            assertEquals(0, dbStock());
            assertEquals(20, jdbc.queryForObject("SELECT COUNT(*) FROM tb_seckill_request WHERE state='FAILED'", Integer.class));
        } finally { pool.shutdownNow(); }
    }

    @Test void concurrentSameUserDifferentIdsCreateOnlyOneOrder() throws Exception {
        activity(1, 10);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Void>> work = new ArrayList<>();
            for (int i = 1; i <= 16; i++) {
                OrderRequest request = new OrderRequest(1000 + i, 1, 1, System.currentTimeMillis());
                work.add(() -> { tx.process(request); return null; });
            }
            for (Future<Void> result : pool.invokeAll(work)) { result.get(); }
            assertEquals(1, countOrders());
            assertEquals(9, dbStock());
        } finally { pool.shutdownNow(); }
    }

    @Test void inactiveActivityIsNeverOpenedByPublication() {
        jdbc.update("INSERT INTO tb_seckill_voucher(voucher_id,stock) VALUES(1,10)");
        jdbc.update("INSERT INTO tb_seckill_publish(voucher_id,initial_stock,begin_at,end_at,activity_state) " +
                "VALUES(1,10,1,?,'INACTIVE')", System.currentTimeMillis() + 60000);
        maintenance.publishActivities();
        assertEquals("INACTIVE", store.admit(1, 1, 101));
        assertEquals("10", redis.opsForValue().get(stock(1)));
    }

    @Test void backoffSkipsPendingUntilDueThenRecoversIt() throws Exception {
        activity(1, 10);
        admit(101, 1);
        MapRecord<String, Object, Object> message = readAsCrashedConsumer();
        redis.opsForZSet().add(RETRY_DUE, message.getId().getValue(), System.currentTimeMillis() + 60000);
        Thread.sleep(10);
        worker.recoverPending();
        assertEquals(1, pending());
        assertEquals(0, countOrders());
        redis.opsForZSet().add(RETRY_DUE, message.getId().getValue(), 0);
        worker.recoverPending();
        assertEquals(0, pending());
        assertEquals(1, countOrders());
    }

    private void activity(long voucher, int stock) {
        long now = System.currentTimeMillis();
        jdbc.update("INSERT INTO tb_seckill_voucher(voucher_id,stock) VALUES(?,?)", voucher, stock);
        jdbc.update("INSERT INTO tb_seckill_publish(voucher_id,initial_stock,begin_at,end_at) VALUES(?,?,?,?)",
                voucher, stock, now - 10000, now + 600000);
        maintenance.publishActivities();
    }

    private OrderRequest admit(long id, long user) {
        assertEquals("ACCEPTED|" + id, store.admit(1, user, id));
        return store.find(id);
    }

    private MapRecord<String, Object, Object> readAsCrashedConsumer() {
        return redis.opsForStream().read(Consumer.from(GROUP, "crashed-instance"), StreamReadOptions.empty().count(1),
                StreamOffset.create(STREAM, ReadOffset.lastConsumed())).get(0);
    }

    private int countOrders() { return jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order", Integer.class); }
    private int dbStock() { return jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=1", Integer.class); }
    private long pending() { return redis.opsForStream().pending(STREAM, GROUP).getTotalPendingMessages(); }
}
