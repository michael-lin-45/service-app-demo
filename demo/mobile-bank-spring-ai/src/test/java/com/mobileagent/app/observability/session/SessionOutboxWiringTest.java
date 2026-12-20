package com.mobileagent.app.observability.session;

import com.mobileagent.app.observability.SessionBridge;
import com.mobileagent.app.observability.config.ObservabilityConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.autoconfigure.sql.init.SqlInitializationAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class SessionOutboxWiringTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DataSourceAutoConfiguration.class,
                    JdbcTemplateAutoConfiguration.class,
                    DataSourceTransactionManagerAutoConfiguration.class,
                    SqlInitializationAutoConfiguration.class,
                    JacksonAutoConfiguration.class))
            .withUserConfiguration(
                    ObservabilityConfiguration.class,
                    SessionOutboxConfiguration.class)
            .withPropertyValues(
                    "spring.datasource.url=jdbc:h2:mem:outbox-wiring;DB_CLOSE_DELAY=-1",
                    "spring.datasource.driver-class-name=org.h2.Driver",
                    "spring.sql.init.mode=always",
                    "spring.sql.init.schema-locations=classpath:db/migration/demo/V001__session_outbox.sql",
                    "observability.session.backend-url=http://127.0.0.1:19090");

    @Test
    void wiresTheOutboxPublisherDispatcherTransportAndCompatibilityBridge() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(OutboxEventRepository.class);
            assertThat(context).hasSingleBean(SessionEventPublisher.class);
            assertThat(context).hasSingleBean(SessionEventTransport.class);
            assertThat(context).hasSingleBean(SessionOutboxDispatcher.class);
            assertThat(context).hasSingleBean(SessionBridge.class);
        });
    }
}
