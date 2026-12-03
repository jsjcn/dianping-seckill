package com.hmdp.support.knowledge;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Same knowledge-improvement invariants, using an actual isolated MySQL schema. */
@EnabledIfEnvironmentVariable(named="MYSQL_LIVE_TESTS",matches="true")
class LiveMysqlKnowledgeGapTest extends KnowledgeGapTest {
    @DynamicPropertySource static void mysql(DynamicPropertyRegistry registry) {
        String url=System.getenv("SUPPORT_LIVE_DB_URL");
        if(url==null || !url.matches("jdbc:mysql://[^/]+/hmdp_support_test_[a-f0-9]+\\?.*")) throw new IllegalStateException("Dedicated test schema required");
        registry.add("spring.datasource.url",()->url);
        registry.add("spring.datasource.username",()->System.getenv("SUPPORT_LIVE_DB_USERNAME"));
        registry.add("spring.datasource.password",()->System.getenv("SUPPORT_LIVE_DB_PASSWORD"));
        registry.add("support.index-path",()->"./target/mysql-gap-index");
    }
}
