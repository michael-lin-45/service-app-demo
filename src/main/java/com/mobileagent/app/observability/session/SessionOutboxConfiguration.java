package com.mobileagent.app.observability.session;

import java.time.Clock;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.observability.SessionBridge;
import com.mobileagent.app.observability.config.ObservabilityProperties;
import com.mobileagent.app.observability.payload.PayloadStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
        prefix = "observability.session",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class SessionOutboxConfiguration {

    @Bean
    @ConditionalOnProperty(
            prefix = "observability.session",
            name = "schema-auto-init",
            havingValue = "true",
            matchIfMissing = true)
    SessionSchemaInitializer sessionSchemaInitializer(JdbcTemplate jdbcTemplate) {
        return new SessionSchemaInitializer(jdbcTemplate);
    }

    @Bean
    @ConditionalOnMissingBean(OutboxEventRepository.class)
    OutboxEventRepository outboxEventRepository(JdbcTemplate jdbcTemplate) {
        return new JdbcOutboxEventRepository(jdbcTemplate);
    }

    @Bean
    @ConditionalOnMissingBean(SessionEventPublisher.class)
    SessionEventPublisher sessionEventPublisher(
            OutboxEventRepository repository,
            ObjectMapper objectMapper) {
        return new TransactionalSessionEventPublisher(repository, objectMapper, Clock.systemUTC());
    }

    @Bean
    @ConditionalOnMissingBean(SessionBridge.class)
    SessionBridge sessionBridge(
            SessionEventPublisher publisher,
            ObjectProvider<PayloadStore> payloadStore,
            @Value("${observability.session.spring-product-receipt.sender-enabled:false}") boolean productReceiptEnabled,
            @Value("${observability.session.spring-transfer-receipt.sender-enabled:false}") boolean transferReceiptEnabled) {
        return new SessionBridge(publisher, payloadStore.getIfAvailable(), productReceiptEnabled, transferReceiptEnabled);
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "observability.session",
            name = "transport",
            havingValue = "http",
            matchIfMissing = true)
    @ConditionalOnMissingBean(SessionEventTransport.class)
    SessionEventTransport sessionEventTransport(
            ObservabilityProperties properties,
            ObjectMapper objectMapper,
            @Value("${OBS_INGEST_TOKEN:}") String ingestToken) {
        ObservabilityProperties.Session session = properties.session();
        return new HttpSessionEventTransport(
                session.getBackendUrl(),
                objectMapper,
                session.getRequestTimeout(),
                ingestToken);
    }

    @Bean
    DispatcherSettings dispatcherSettings(ObservabilityProperties properties) {
        ObservabilityProperties.Dispatcher dispatcher = properties.session().getDispatcher();
        return new DispatcherSettings(
                dispatcher.getBatchSize(),
                dispatcher.getMaxAttempts(),
                dispatcher.getInitialBackoff(),
                dispatcher.getMaxBackoff(),
                dispatcher.getStaleAfter());
    }

    @Bean
    @ConditionalOnMissingBean(SessionOutboxDispatcher.class)
    SessionOutboxDispatcher sessionOutboxDispatcher(
            OutboxEventRepository repository,
            SessionEventTransport transport,
            ObjectMapper objectMapper,
            DispatcherSettings settings) {
        return new SessionOutboxDispatcher(
                repository,
                transport,
                objectMapper,
                settings,
                Clock.systemUTC(),
                "dispatcher-" + UUID.randomUUID());
    }
}
