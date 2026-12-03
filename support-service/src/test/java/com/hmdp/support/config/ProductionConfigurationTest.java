package com.hmdp.support.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.*;

class ProductionConfigurationTest {
    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner().withUserConfiguration(ProductionConfiguration.class).withPropertyValues(
            "spring.profiles.active=prod","spring.datasource.url=jdbc:mysql://127.0.0.1:13316/support_prod",
            "spring.datasource.username=support_service","spring.datasource.password=test-only-password",
            "support.business-token="+"b".repeat(32),"support.internal-token="+"r".repeat(32),"support.deepseek-key="+"k".repeat(32),
            "support.business-url=http://127.0.0.1:8081","support.embedding-url=http://127.0.0.1:8092",
            "support.index-path="+Path.of("target/prod-index").toAbsolutePath(),"support.demo=false");
    }
    @Test void validExplicitLocalDependenciesPass() { runner().run(context -> assertThat(context).hasNotFailed()); }
    @Test void missingSecretFailsWithoutDisclosingItsValue() {
        String secret="private-key-short";
        runner().withPropertyValues("support.deepseek-key="+secret).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("support.deepseek-key").hasStackTraceContaining("Missing or insufficient");
            assertThat(context.getStartupFailure().toString()).doesNotContain(secret);
        });
    }
    @Test void refusesH2RootRelativeIndexAndDemo() {
        for(String property:new String[]{"spring.datasource.url=jdbc:h2:mem:test","spring.datasource.username=root","support.index-path=./index","support.demo=true"})
            runner().withPropertyValues(property).run(context -> assertThat(context).hasFailed());
    }
    @Test void remoteInternalDependenciesRequireTls() {
        runner().withPropertyValues("support.business-url=http://business.internal:8081").run(context -> assertThat(context).hasFailed());
        runner().withPropertyValues("support.embedding-url=https://rag.internal").run(context -> assertThat(context).hasNotFailed());
        runner().withPropertyValues("support.embedding-url=https://user:secret@rag.internal").run(context -> assertThat(context).hasFailed());
    }
    @Test void remoteMysqlRequiresIdentityVerificationAndSeparateCredentials() {
        runner().withPropertyValues("spring.datasource.url=jdbc:mysql://db.internal/support_prod?sslMode=REQUIRED").run(context -> assertThat(context).hasFailed());
        runner().withPropertyValues("spring.datasource.url=jdbc:mysql://db.internal/support_prod?sslMode=VERIFY_IDENTITY&serverTimezone=UTC").run(context -> assertThat(context).hasNotFailed());
        runner().withPropertyValues("spring.datasource.url=jdbc:mysql://127.0.0.1/support_prod?password=secret").run(context -> assertThat(context).hasFailed());
    }
    @Test void nonProductionProfileIsUnaffected() {
        new ApplicationContextRunner().withUserConfiguration(ProductionConfiguration.class).withPropertyValues("spring.profiles.active=test")
            .run(context -> assertThat(context).hasNotFailed());
    }
}
