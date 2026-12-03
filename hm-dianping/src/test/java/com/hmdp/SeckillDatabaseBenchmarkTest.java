package com.hmdp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.config.SeckillProperties;
import com.hmdp.service.seckill.*;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import javax.sql.DataSource;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.hmdp.service.seckill.SeckillRedisStore.*;

/** Saturated finite workloads, no injected latency, identical durable settings and no admission rejection. */
@EnabledIfSystemProperty(named="seckill.databaseBenchmark", matches="true")
class SeckillDatabaseBenchmarkTest {
    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Config {
        @Bean(destroyMethod = "close") DataSource dataSource() {
            HikariConfig c = new HikariConfig();
            c.setJdbcUrl("jdbc:mysql://127.0.0.1:13316/hmdp_benchmark?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai&characterEncoding=utf8");
            c.setUsername("root"); c.setPassword("hmdp_test_only");
            c.setMaximumPoolSize(8); c.setMinimumIdle(2); c.setConnectionTimeout(3000);
            return new HikariDataSource(c);
        }
        @Bean JdbcTemplate jdbc(DataSource ds) { return new JdbcTemplate(ds); }
        @Bean PlatformTransactionManager transactionManager(DataSource ds) { return new DataSourceTransactionManager(ds); }
        @Bean SeckillProperties properties() { return new SeckillProperties(); }
        @Bean OrderTransactionService transactions(JdbcTemplate jdbc, SeckillProperties p) { return new OrderTransactionService(jdbc, p); }
        @Bean(destroyMethod = "destroy") LettuceConnectionFactory redisConnectionFactory() {
            RedisStandaloneConfiguration c = new RedisStandaloneConfiguration("127.0.0.1", 16389);
            c.setDatabase(14);
            return new LettuceConnectionFactory(c);
        }
        @Bean StringRedisTemplate redis(LettuceConnectionFactory f) { return new StringRedisTemplate(f); }
    }

    @Test void compareRealDatabaseAndWorkerThroughput() throws Exception {
        ((ch.qos.logback.classic.Logger)org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME))
                .setLevel(ch.qos.logback.classic.Level.WARN);
        int count=Integer.getInteger("dbbench.count",512);
        int repeat=Integer.getInteger("dbbench.repeat",0);
        assertTrue(count>=128 && count<=4096);
        List<Map<String,Object>> results=new ArrayList<>();
        try(AnnotationConfigApplicationContext ctx=new AnnotationConfigApplicationContext(Config.class)) {
            JdbcTemplate jdbc=ctx.getBean(JdbcTemplate.class);
            assertEquals("hmdp_benchmark",jdbc.queryForObject("SELECT DATABASE()",String.class));
            List<Long> users=jdbc.queryForList("SELECT DISTINCT customer_id FROM retail_event WHERE customer_id IS NOT NULL AND quantity>0 ORDER BY customer_id LIMIT "+count,Long.class);
            assertEquals(count,users.size());
            StringRedisTemplate redis=ctx.getBean(StringRedisTemplate.class);
            SeckillProperties p=ctx.getBean(SeckillProperties.class);
            OrderTransactionService tx=ctx.getBean(OrderTransactionService.class);
            p.setCompletionFlushEnabled(true); p.setMicrobatchSize(32);
            for(String path:Arrays.asList("transaction","worker")) {
                for(int activities:Arrays.asList(1,32)) {
                    List<Boolean> modes=new ArrayList<>(Arrays.asList(false,true));
                    if(repeat%2==1) Collections.reverse(modes);
                    for(boolean batch:modes) {
                        for(String table:Arrays.asList("tb_seckill_request","tb_seckill_publish","tb_voucher_order","tb_seckill_voucher")) jdbc.execute("DROP TABLE IF EXISTS "+table);
                        new ResourceDatabasePopulator(new ClassPathResource("seckill-base.sql"),new ClassPathResource("db/migration/V2__reliable_seckill.sql")).execute(ctx.getBean(DataSource.class));
                        redis.execute((RedisCallback<Object>) c->{c.flushDb();return null;});
                        long now=System.currentTimeMillis();
                        for(int v=1;v<=activities;v++) {
                            jdbc.update("INSERT INTO tb_seckill_voucher(voucher_id,stock) VALUES(?,?)",v,count);
                            jdbc.update("INSERT INTO tb_seckill_publish(voucher_id,initial_stock,begin_at,end_at) VALUES(?,?,?,?)",v,count,now-10000,now+600000);
                        }
                        SeckillRedisStore store=new SeckillRedisStore(redis);
                        SeckillMaintenance maintenance=new SeckillMaintenance(jdbc,store,tx,redis,p);
                        SeckillOrderWorker worker=new SeckillOrderWorker(redis,store,tx,maintenance,p,jdbc);
                        maintenance.publishActivities(); worker.ensureGroup(); p.setMicrobatchEnabled(batch);
                        List<OrderRequest> requests=new ArrayList<>();
                        Random random=new Random(20260930);
                        for(int i=0;i<count;i++) {
                            long v=1+random.nextInt(activities);
                            if(path.equals("worker")) {
                                assertEquals("ACCEPTED|"+(100000+i),store.admit(v,users.get(i),100000+i));
                                requests.add(store.find(100000+i));
                            } else requests.add(new OrderRequest(100000+i,users.get(i),v,now));
                        }
                        Map<String,Long> before=counters(jdbc);
                        List<Double> commitDurations=new ArrayList<>();
                        long start=System.nanoTime();
                        if(path.equals("worker")) {
                            while(jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order",Integer.class)<count) {
                                worker.readOnce();
                                assertTrue(System.nanoTime()-start<90000000000L,"Worker deadline exceeded");
                            }
                            while(jdbc.queryForObject("SELECT COUNT(*) FROM tb_seckill_request WHERE redis_synced=0",Integer.class)>0) {
                                maintenance.synchronizeResults();
                                assertTrue(System.nanoTime()-start<90000000000L,"Outbox deadline exceeded");
                            }
                        } else {
                            for(int offset=0;offset<count;offset+=32) {
                                Map<Long,List<OrderRequest>> groups=new LinkedHashMap<>();
                                for(OrderRequest r:requests.subList(offset,Math.min(offset+32,count))) groups.computeIfAbsent(r.getVoucherId(),k->new ArrayList<>()).add(r);
                                for(List<OrderRequest> group:groups.values()) {
                                    if(batch) {
                                        long t=System.nanoTime(); tx.processBatch(group); commitDurations.add((System.nanoTime()-t)/1e6);
                                    } else for(OrderRequest r:group) {
                                        long t=System.nanoTime(); tx.process(r); commitDurations.add((System.nanoTime()-t)/1e6);
                                    }
                                }
                            }
                        }
                        double seconds=(System.nanoTime()-start)/1e9;
                        Map<String,Long> after=counters(jdbc);
                        assertEquals(count,jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order",Integer.class));
                        assertEquals(activities*count-count,jdbc.queryForObject("SELECT SUM(stock) FROM tb_seckill_voucher",Integer.class));
                        assertEquals(count,jdbc.queryForObject("SELECT COUNT(*) FROM tb_seckill_request WHERE state='SUCCESS'",Integer.class));
                        if(path.equals("worker")) {
                            assertEquals(0L,redis.opsForZSet().zCard(PENDING));
                            assertEquals(0L,redis.opsForStream().pending(STREAM,GROUP).getTotalPendingMessages());
                        }
                        Map<String,Object> row=new LinkedHashMap<>();
                        row.put("repeat",repeat); row.put("path",path); row.put("activities",activities); row.put("batch",batch);
                        row.put("orders",count); row.put("seconds",seconds); row.put("ordersPerSecond",count/seconds);
                        Map<String,Long> delta=new LinkedHashMap<>(); before.forEach((k,v)->delta.put(k,after.get(k)-v)); row.put("sqlCounters",delta);
                        row.put("durability",jdbc.queryForMap("SELECT @@innodb_flush_log_at_trx_commit AS redoFlush,@@sync_binlog AS binlogSync,@@log_bin AS binlogEnabled"));
                        if(!commitDurations.isEmpty()) { Collections.sort(commitDurations); row.put("transactionP99Millis",commitDurations.get((int)Math.ceil(commitDurations.size()*0.99)-1)); }
                        results.add(row); System.out.println("DATABASE_BENCH "+new ObjectMapper().writeValueAsString(row));
                        worker.stop();
                        Path file=Paths.get("benchmark/results/database-throughput-"+repeat+".json");
                        Files.write(file,new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsBytes(results));
                    }
                }
            }
        }
    }
    private Map<String,Long> counters(JdbcTemplate jdbc) {
        Map<String,Long> values=new LinkedHashMap<>();
        for(Map<String,Object> row:jdbc.queryForList("SHOW GLOBAL STATUS WHERE Variable_name IN ('Com_select','Com_insert','Com_update','Com_commit','Com_rollback','Innodb_row_lock_waits','Innodb_row_lock_time')"))
            values.put(row.get("Variable_name").toString(),Long.parseLong(row.get("Value").toString()));
        return values;
    }
}
