package com.mobileagent.app.observability.payload;

import java.util.Base64;

import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.observability.config.ObservabilityConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import static org.assertj.core.api.Assertions.assertThat;

class PayloadConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(
                    ObservabilityConfiguration.class,
                    PayloadConfiguration.class,
                    TestInfrastructure.class);

    @Test
    void doesNotCreatePayloadStoreWithoutAnInjectedKey() {
        contextRunner.run(context -> assertThat(context).doesNotHaveBean(PayloadStore.class));
    }

    @Test
    void createsEncryptedStoreOnlyForAnExplicit256BitKey() {
        String key = Base64.getEncoder().encodeToString(new byte[32]);
        contextRunner
                .withPropertyValues(
                        "observability.payload.key-base64=" + key,
                        "observability.payload.key-version=test-v1")
                .run(context -> assertThat(context).hasSingleBean(PayloadStore.class));
    }

    @Configuration(proxyBeanMethods = false)
    static class TestInfrastructure {

        @Bean(destroyMethod = "shutdown")
        DataSource dataSource() {
            return new EmbeddedDatabaseBuilder()
                    .generateUniqueName(true)
                    .setType(EmbeddedDatabaseType.H2)
                    .build();
        }

        @Bean
        JdbcTemplate jdbcTemplate(DataSource dataSource) {
            return new JdbcTemplate(dataSource);
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper().findAndRegisterModules();
        }
    }
}
