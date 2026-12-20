package com.mobileagent.app.observability.session;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringJUnitConfig(OutboxTestConfiguration.class)
class TransactionalSessionEventPublisherTest {

    @Autowired
    private SessionEventPublisher publisher;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    @BeforeEach
    void clearTables() {
        jdbcTemplate.update("DELETE FROM session_outbox");
        jdbcTemplate.update("DELETE FROM session_sequence");
    }

    @Test
    void transactionRollbackAlsoRollsBackTheOutboxRow() {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);

        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
            publisher.publish(turnCompleted("session-rollback", "trace-rollback"));
            throw new IllegalStateException("force business rollback");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(countOutboxRows()).isZero();
    }

    @Test
    void successfulPublishPersistsVersionedUniqueEventsAndDurableSequence() {
        SessionEvent first = turnCompleted("session-sequence", "trace-1");
        SessionEvent second = turnCompleted("session-sequence", "trace-2");

        publisher.publish(first);
        publisher.publish(second);

        assertThat(first.eventId()).isNotBlank().isNotEqualTo(second.eventId());
        assertThat(first.schemaVersion()).isEqualTo(SessionEvent.CURRENT_SCHEMA_VERSION);
        assertThat(countOutboxRows()).isEqualTo(2);
        assertThat(jdbcTemplate.queryForList(
                "SELECT sequence_no FROM session_outbox ORDER BY sequence_no",
                Long.class)).containsExactly(1L, 2L);
        assertThat(jdbcTemplate.queryForList(
                "SELECT status FROM session_outbox ORDER BY id",
                String.class)).containsOnly(OutboxStatus.PENDING.name());
    }

    private SessionEvent turnCompleted(String sessionId, String traceId) {
        return SessionEvent.create(
                SessionEventType.TURN_COMPLETED,
                sessionId,
                "turn-1",
                traceId,
                null,
                null,
                "bank.transfer",
                "COMPLETED",
                null,
                Map.of("intent", "transfer", "business_result_code", "SUCCESS"));
    }

    private int countOutboxRows() {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM session_outbox", Integer.class);
        return count == null ? 0 : count;
    }
}
