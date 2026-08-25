package com.mobileagent.app.observability.session;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

@TestConfiguration(proxyBeanMethods = false)
@EnableTransactionManagement
class OutboxTestConfiguration {

    private static final Clock OUTBOX_CLOCK = Clock.fixed(
            Instant.parse("2026-08-25T04:00:00Z"),
            ZoneOffset.UTC);

    @Bean
    DataSource outboxTestDataSource() {
        return new EmbeddedDatabaseBuilder()
                .generateUniqueName(true)
                .setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:db/migration/demo/V001__session_outbox.sql")
                .build();
    }

    @Bean
    JdbcTemplate outboxJdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    @Bean
    PlatformTransactionManager outboxTransactionManager(DataSource dataSource) {
        return new JdbcTransactionManager(dataSource);
    }

    @Bean
    ObjectMapper outboxObjectMapper() {
        return new ObjectMapper().findAndRegisterModules();
    }

    @Bean
    OutboxEventRepository outboxEventRepository(JdbcTemplate jdbcTemplate) {
        return new JdbcOutboxEventRepository(jdbcTemplate);
    }

    @Bean
    SessionEventPublisher sessionEventPublisher(
            OutboxEventRepository repository,
            ObjectMapper objectMapper) {
        return new TransactionalSessionEventPublisher(repository, objectMapper, OUTBOX_CLOCK);
    }
}
