package com.hmdp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.config.SeckillProperties;
import com.hmdp.service.seckill.*;
import com.hmdp.support.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import javax.sql.DataSource;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfSystemProperty(named="seckill.integration",matches="true")
class SupportBridgeTest {
    private static AnnotationConfigApplicationContext context;
    private static JdbcTemplate jdbc;
    private static SupportBridgeService bridge;
    private static OrderTransactionService orders;
    private static final String URL="jdbc:mysql://127.0.0.1:13316/";
    private static final String OPTIONS="?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai&characterEncoding=utf8";
    @Configuration @EnableTransactionManagement(proxyTargetClass=true)
    static class Config {
        @Bean DataSource source() { return new DriverManagerDataSource(URL+"hmdp_support_bridge_test"+OPTIONS,"root","hmdp_test_only"); }
        @Bean JdbcTemplate jdbc(DataSource source) { return new JdbcTemplate(source); }
        @Bean PlatformTransactionManager manager(DataSource source) { return new DataSourceTransactionManager(source); }
        @Bean SeckillProperties properties() { return new SeckillProperties(); }
        @Bean OrderTransactionService orders(JdbcTemplate jdbc,SeckillProperties p) { return new OrderTransactionService(jdbc,p); }
        @Bean SeckillRedisStore redis() { return mock(SeckillRedisStore.class); }
        @Bean PurchasePolicySnapshots policies(JdbcTemplate jdbc) { return new PurchasePolicySnapshots(jdbc); }
        @Bean SupportBridgeService bridge(JdbcTemplate jdbc,OrderTransactionService orders,SeckillRedisStore redis,PlatformTransactionManager manager) { return new SupportBridgeService(jdbc,orders,redis,new ObjectMapper(),manager); }
    }
    @BeforeAll static void setup() {
        new JdbcTemplate(new DriverManagerDataSource(URL+"mysql"+OPTIONS,"root","hmdp_test_only")).execute("CREATE DATABASE IF NOT EXISTS hmdp_support_bridge_test CHARACTER SET utf8mb4");
        context=new AnnotationConfigApplicationContext(Config.class); jdbc=context.getBean(JdbcTemplate.class); bridge=context.getBean(SupportBridgeService.class); orders=context.getBean(OrderTransactionService.class);
        assertEquals("hmdp_support_bridge_test",jdbc.queryForObject("SELECT DATABASE()",String.class));
        for(String name:Arrays.asList("tb_support_operation","tb_order_policy_snapshot","tb_support_policy_binding","tb_seckill_request","tb_seckill_publish","tb_voucher_order","tb_seckill_voucher","tb_voucher","tb_shop")) jdbc.execute("DROP TABLE IF EXISTS "+name);
        new ResourceDatabasePopulator(new ClassPathResource("seckill-base.sql"),new ClassPathResource("db/migration/V2__reliable_seckill.sql"),new ClassPathResource("db/migration/V3__support_bridge.sql")).execute(context.getBean(DataSource.class));
        jdbc.execute("CREATE TABLE tb_voucher(id BIGINT PRIMARY KEY,shop_id BIGINT,title VARCHAR(100),sub_title VARCHAR(100),rules VARCHAR(1000),pay_value BIGINT,actual_value BIGINT,type INT,status INT)");
        jdbc.execute("CREATE TABLE tb_shop(id BIGINT PRIMARY KEY,name VARCHAR(100),address VARCHAR(100),open_hours VARCHAR(100))");
        jdbc.update("INSERT INTO tb_shop VALUES (1,'测试门店','测试地址','10:00-22:00')");
        jdbc.update("INSERT INTO tb_voucher VALUES (1,1,'测试券','测试说明','未经审核的原始文案',4900,5000,1,1)");
    }
    @BeforeEach void reset() {
        org.mockito.Mockito.reset(context.getBean(SeckillRedisStore.class));
        jdbc.execute("DROP TRIGGER IF EXISTS fail_support_receipt");
        for(String name:Arrays.asList("tb_support_operation","tb_order_policy_snapshot","tb_support_policy_binding","tb_voucher_order","tb_seckill_request","tb_seckill_voucher")) jdbc.update("DELETE FROM "+name);
        jdbc.update("INSERT INTO tb_seckill_voucher VALUES (1,10)");
    }
    @AfterAll static void close() { if(context!=null) context.close(); }
    private OrderRequest create(long id,long user) { OrderRequest request=new OrderRequest(id,user,1,System.currentTimeMillis()); orders.process(request); return request; }
    private Map<String,Object> cancel(String operation,long order) { return bridge.cancel(101,operation,order,SupportBridgeService.hash(101,order)); }
    @Test void repeatOperationReturnsDurableReceiptAndRestocksOnce() {
        create(1001,101); String id=UUID.randomUUID().toString(); Map<String,Object> first=cancel(id,1001);
        assertEquals("SUCCEEDED",first.get("state")); assertEquals(first,cancel(id,1001)); assertEquals(first,bridge.operation(101,id));
        assertEquals(Integer.valueOf(10),jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher",Integer.class));
        assertEquals(Integer.valueOf(1),jdbc.queryForObject("SELECT COUNT(*) FROM tb_support_operation",Integer.class));
    }
    @Test void receiptFailureRollsBackCancellationAndInventoryTogether() {
        create(1001,101); String id=UUID.randomUUID().toString();
        jdbc.execute("CREATE TRIGGER fail_support_receipt BEFORE UPDATE ON tb_support_operation FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test receipt failure'");
        assertThrows(RuntimeException.class,()->cancel(id,1001));
        assertEquals(Integer.valueOf(1),jdbc.queryForObject("SELECT status FROM tb_voucher_order",Integer.class));
        assertEquals(Integer.valueOf(9),jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher",Integer.class));
        assertEquals(Integer.valueOf(0),jdbc.queryForObject("SELECT COUNT(*) FROM tb_support_operation",Integer.class));
        jdbc.execute("DROP TRIGGER fail_support_receipt"); assertEquals("SUCCEEDED",cancel(id,1001).get("state"));
    }
    @Test void concurrentRetriesSerializeOnOperationId() throws Exception {
        create(1001,101); String id=UUID.randomUUID().toString(); ExecutorService pool=Executors.newFixedThreadPool(2);
        try { Future<Map<String,Object>> a=pool.submit(()->cancel(id,1001)); Future<Map<String,Object>> b=pool.submit(()->cancel(id,1001)); assertEquals(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS)); }
        finally { pool.shutdownNow(); }
        assertEquals(Integer.valueOf(10),jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher",Integer.class));
    }
    @Test void operationIdCannotBeReboundToDifferentParametersOrOwner() {
        create(1001,101); String id=UUID.randomUUID().toString(); cancel(id,1001);
        assertEquals("OPERATION_PARAMETER_MISMATCH",assertThrows(BridgeException.class,()->cancel(id,1002)).getCode());
        assertEquals(404,assertThrows(BridgeException.class,()->bridge.operation(102,id)).getStatus());
        assertEquals(400,assertThrows(BridgeException.class,()->bridge.cancel(101,UUID.randomUUID().toString(),1001,"wrong")).getStatus());
    }
    @Test void paidOrderRejectionIsPersistedWithoutCancellingOrRestocking() {
        OrderRequest request=create(1001,101); assertTrue(orders.confirmPayment(request));
        String id=UUID.randomUUID().toString(); Map<String,Object> receipt=cancel(id,1001);
        assertEquals("REJECTED",receipt.get("state")); assertEquals("NOT_UNPAID",receipt.get("code")); assertEquals(receipt,bridge.operation(101,id));
        assertEquals(Integer.valueOf(2),jdbc.queryForObject("SELECT status FROM tb_voucher_order",Integer.class));
        assertEquals(Integer.valueOf(9),jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher",Integer.class));
    }
    @Test void paymentRacingCancellationCannotProducePaidAndRestockedOrder() throws Exception {
        OrderRequest request=create(1001,101); ExecutorService pool=Executors.newFixedThreadPool(2);
        try { Future<Boolean> pay=pool.submit(()->orders.confirmPayment(request)); Future<Map<String,Object>> cancel=pool.submit(()->cancel(UUID.randomUUID().toString(),1001)); pay.get(10,TimeUnit.SECONDS); cancel.get(10,TimeUnit.SECONDS); }
        finally { pool.shutdownNow(); }
        int status=jdbc.queryForObject("SELECT status FROM tb_voucher_order",Integer.class), stock=jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher",Integer.class);
        assertTrue((status==2 && stock==9)||(status==4 && stock==10));
    }
    @Test void orderOwnershipIsCheckedAndCatalogPriceIsNotInventedAsPaidAmount() {
        create(1001,101); Map<String,Object> detail=bridge.order(101,1001);
        assertEquals("UNPAID",detail.get("status")); assertEquals("MISSING",detail.get("policySnapshotStatus"));
        assertFalse(detail.containsKey("paidAmount")); assertFalse(detail.containsKey("priceCents")); assertFalse(detail.containsKey("user_id"));
        assertEquals(404,assertThrows(BridgeException.class,()->bridge.order(102,1001)).getStatus());
        assertTrue(bridge.myOrders(102).isEmpty()); assertEquals(1,bridge.myOrders(101).size());
    }
    @Test void missingOrderProducesExplicitRejectedReceipt() {
        Map<String,Object> receipt=cancel(UUID.randomUUID().toString(),9999);
        assertEquals("REJECTED",receipt.get("state")); assertEquals("ORDER_NOT_FOUND",receipt.get("code"));
    }
    @Test void committedReceiptCanReplayEvenWhenRequestCacheIsUnavailable() {
        create(1001,101); String id=UUID.randomUUID().toString(); Map<String,Object> receipt=cancel(id,1001);
        jdbc.update("DELETE FROM tb_seckill_request WHERE id=1001");
        when(context.getBean(SeckillRedisStore.class).find(1001)).thenThrow(new IllegalStateException("cache unavailable"));
        assertEquals(receipt,cancel(id,1001)); verify(context.getBean(SeckillRedisStore.class),never()).find(1001);
    }
    @Test void orderKeepsPolicyVersionSelectedAtAdmissionAcrossLaterPublication() {
        PurchasePolicySnapshots policies=context.getBean(PurchasePolicySnapshots.class); String one=UUID.randomUUID().toString(),two=UUID.randomUUID().toString(); String checksum=String.join("",Collections.nCopies(64,"a"));
        policies.bind(1,1,one,1,checksum);
        jdbc.update("UPDATE tb_support_policy_binding SET effective_at=DATE_SUB(CURRENT_TIMESTAMP(6),INTERVAL 1 SECOND)");
        create(1001,101); policies.bind(1,2,two,2,checksum);
        assertEquals(one,bridge.order(101,1001).get("purchasedPolicyId"));
        assertEquals("CAPTURED",bridge.order(101,1001).get("policySnapshotStatus"));
        assertEquals("POLICY_BINDING_SUPERSEDED",assertThrows(BridgeException.class,()->policies.bind(1,1,one,1,checksum)).getCode());
    }
    @Test void oldAdmissionDoesNotGetNewlyPublishedPolicyAndIsNeverBackfilled() {
        long old=System.currentTimeMillis()-2000; PurchasePolicySnapshots policies=context.getBean(PurchasePolicySnapshots.class);
        policies.bind(1,1,UUID.randomUUID().toString(),1,String.join("",Collections.nCopies(64,"b")));
        orders.process(new OrderRequest(1001,101,1,old));
        assertEquals("MISSING",bridge.order(101,1001).get("policySnapshotStatus"));
        orders.process(new OrderRequest(1001,101,1,old)); assertEquals("MISSING",bridge.order(101,1001).get("policySnapshotStatus"));
    }
    @Test void withdrawalTombstonePreventsNewSnapshotsAndBatchCapturesAtomically() {
        PurchasePolicySnapshots policies=context.getBean(PurchasePolicySnapshots.class); String doc=UUID.randomUUID().toString();
        policies.bind(1,1,doc,1,String.join("",Collections.nCopies(64,"c"))); jdbc.update("UPDATE tb_support_policy_binding SET effective_at=DATE_SUB(CURRENT_TIMESTAMP(6),INTERVAL 2 SECOND)");
        long now=System.currentTimeMillis(); orders.processBatch(Arrays.asList(new OrderRequest(1001,101,1,now),new OrderRequest(1002,102,1,now)));
        assertEquals(Integer.valueOf(2),jdbc.queryForObject("SELECT COUNT(*) FROM tb_order_policy_snapshot",Integer.class));
        policies.bind(1,2,null,null,null); jdbc.update("UPDATE tb_support_policy_binding SET effective_at=DATE_SUB(CURRENT_TIMESTAMP(6),INTERVAL 1 SECOND) WHERE binding_version=2");
        create(1003,103); assertEquals("MISSING",bridge.order(103,1003).get("policySnapshotStatus"));
        assertEquals(doc,bridge.order(101,1001).get("purchasedPolicyId"));
    }
}
