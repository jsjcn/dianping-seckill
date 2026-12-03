package com.hmdp.support.knowledge;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Runs all knowledge/retrieval invariants against an isolated actual MySQL schema. */
@EnabledIfEnvironmentVariable(named="MYSQL_LIVE_TESTS",matches="true")
class LiveMysqlKnowledgeTest extends KnowledgeRetrievalTest {
    @DynamicPropertySource static void mysql(DynamicPropertyRegistry registry) {
        String url=System.getenv("SUPPORT_LIVE_DB_URL");
        if (url==null || !url.matches("jdbc:mysql://[^/]+/hmdp_support_test_[a-f0-9]+\\?.*")) throw new IllegalStateException("Dedicated test schema required");
        registry.add("spring.datasource.url",() -> url);
        registry.add("spring.datasource.username",() -> System.getenv("SUPPORT_LIVE_DB_USERNAME"));
        registry.add("spring.datasource.password",() -> System.getenv("SUPPORT_LIVE_DB_PASSWORD"));
        registry.add("support.index-path",() -> "./target/mysql-rag-index");
    }
}
