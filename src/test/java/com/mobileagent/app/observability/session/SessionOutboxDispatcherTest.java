package com.mobileagent.app.observability.session;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import static org.assertj.core.api.Assertions.assertThat;

@SpringJUnitConfig(OutboxTestConfiguration.class)
class SessionOutboxDispatcherTest {

    private static final Instant NOW = Instant.parse("2026-08-25T04:00:00Z");
    private static final String CANARY = "PROMPT_CANARY_MUST_NOT_BE_LOGGED";

    @Autowired
    private SessionEventPublisher publisher;

    @Autowired
    private OutboxEventRepository repository;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Logger dispatcherLogger;
    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void setUp() {
        jdbcTemplate.update("DELETE FROM session_outbox");
        jdbcTemplate.update("DELETE FROM session_sequence");
        dispatcherLogger = (Logger) LoggerFactory.getLogger(SessionOutboxDispatcher.class);
        logAppender = new ListAppender<>();
        logAppender.start();
        dispatcherLogger.addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        dispatcherLogger.detachAppender(logAppender);
        logAppender.stop();
    }

    @Test
    void backendFiveHundredReschedulesPendingWithoutLoggingSerializedBody() {
        SessionEvent event = eventWithCanary("event-500");
        publisher.publish(event);
        SessionEventTransport transport = ignored -> DeliveryResult.transientFailure(500, "BACKEND_5XX");

        dispatcher(transport).dispatchOnce();

        Map<String, Object> row = onlyOutboxRow();
        assertThat(row.get("STATUS").toString()).isEqualTo(OutboxStatus.PENDING.name());
        assertThat(((Number) row.get("ATTEMPT_COUNT")).intValue()).isEqualTo(1);
        assertThat(logMessages()).noneMatch(message -> message.contains(CANARY));
        assertThat(logAppender.list).anyMatch(eventLog -> eventLog.getLevel() == Level.WARN);
    }

    @Test
    void backendTwoHundredMarksTheEventSent() {
        publisher.publish(eventWithCanary("event-200"));
        SessionEventTransport transport = ignored -> DeliveryResult.success(200, "SESSION_EVENT_ACCEPTED");

        dispatcher(transport).dispatchOnce();

        Map<String, Object> row = onlyOutboxRow();
        assertThat(row.get("STATUS").toString()).isEqualTo(OutboxStatus.SENT.name());
        assertThat(row.get("SENT_AT")).isNotNull();
        assertThat(logMessages()).noneMatch(message -> message.contains(CANARY));
    }

    @Test
    void backendRecoveryDeliversPendingEventAndDoesNotSendItAgain() {
        publisher.publish(eventWithCanary("event-recovery"));
        AtomicInteger deliveries = new AtomicInteger();
        SessionEventTransport transport = ignored -> deliveries.incrementAndGet() == 1
                ? DeliveryResult.transientFailure(503, "BACKEND_UNAVAILABLE")
                : DeliveryResult.success(200, "SESSION_EVENT_ACCEPTED");
        DispatcherSettings immediateRetry = new DispatcherSettings(
                10,
                10,
                Duration.ofSeconds(1),
                Duration.ofMinutes(1),
                Duration.ofMinutes(1));
        MutableClock recoveryClock = new MutableClock(NOW);
        SessionOutboxDispatcher dispatcher = new SessionOutboxDispatcher(
                repository,
                transport,
                objectMapper,
                immediateRetry,
                recoveryClock,
                "recovery-dispatcher");

        dispatcher.dispatchOnce();
        recoveryClock.advance(Duration.ofSeconds(1));
        dispatcher.dispatchOnce();
        dispatcher.dispatchOnce();

        Map<String, Object> row = onlyOutboxRow();
        assertThat(row.get("STATUS").toString()).isEqualTo(OutboxStatus.SENT.name());
        assertThat(((Number) row.get("ATTEMPT_COUNT")).intValue()).isEqualTo(1);
        assertThat(deliveries).hasValue(2);
        assertThat(logMessages()).noneMatch(message -> message.contains(CANARY));
    }

    private SessionOutboxDispatcher dispatcher(SessionEventTransport transport) {
        DispatcherSettings settings = new DispatcherSettings(
                10,
                10,
                Duration.ofSeconds(1),
                Duration.ofMinutes(1),
                Duration.ofMinutes(1));
        return new SessionOutboxDispatcher(
                repository,
                transport,
                objectMapper,
                settings,
                Clock.fixed(NOW, ZoneOffset.UTC),
                "test-dispatcher");
    }

    private SessionEvent eventWithCanary(String turnId) {
        return SessionEvent.create(
                SessionEventType.TURN_COMPLETED,
                "session-dispatch",
                turnId,
                "0123456789abcdef0123456789abcdef",
                null,
                null,
                "bank.transfer",
                "COMPLETED",
                null,
                Map.of("input_summary", CANARY, "intent", "transfer"));
    }

    private Map<String, Object> onlyOutboxRow() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT * FROM session_outbox");
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }

    private List<String> logMessages() {
        return logAppender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    private static final class MutableClock extends Clock {

        private Instant current;

        private MutableClock(Instant current) {
            this.current = current;
        }

        private void advance(Duration duration) {
            current = current.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
