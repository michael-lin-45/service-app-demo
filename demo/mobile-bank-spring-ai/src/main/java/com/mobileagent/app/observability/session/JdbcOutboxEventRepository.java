package com.mobileagent.app.observability.session;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

public class JdbcOutboxEventRepository implements OutboxEventRepository {

    private final JdbcTemplate jdbcTemplate;

    public JdbcOutboxEventRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public long nextSequence(String producer, String sessionId) {
        int updated = jdbcTemplate.update(
                "UPDATE session_sequence SET last_sequence = last_sequence + 1 "
                        + "WHERE producer = ? AND session_id = ?",
                producer,
                sessionId);
        if (updated == 0) {
            try {
                jdbcTemplate.update(
                        "INSERT INTO session_sequence(producer, session_id, last_sequence) VALUES (?, ?, 1)",
                        producer,
                        sessionId);
            } catch (DuplicateKeyException race) {
                jdbcTemplate.update(
                        "UPDATE session_sequence SET last_sequence = last_sequence + 1 "
                                + "WHERE producer = ? AND session_id = ?",
                        producer,
                        sessionId);
            }
        }
        Long sequence = jdbcTemplate.queryForObject(
                "SELECT last_sequence FROM session_sequence WHERE producer = ? AND session_id = ?",
                Long.class,
                producer,
                sessionId);
        if (sequence == null) {
            throw new IllegalStateException("Failed to allocate SessionEvent sequence");
        }
        return sequence;
    }

    @Override
    public void save(OutboxEvent event) {
        jdbcTemplate.update(
                "INSERT INTO session_outbox("
                        + "producer, event_id, session_id, sequence_no, schema_version, event_type, payload_json, "
                        + "status, attempt_count, next_attempt_at, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                event.producer(),
                event.eventId(),
                event.sessionId(),
                event.sequence(),
                event.schemaVersion(),
                event.eventType().name(),
                event.payloadJson(),
                event.status().name(),
                event.attemptCount(),
                timestamp(event.nextAttemptAt()),
                timestamp(event.createdAt()));
    }

    @Override
    public List<OutboxEvent> claimBatch(
            String owner,
            Instant now,
            Instant staleBefore,
            int batchSize) {
        List<Long> candidateIds = jdbcTemplate.queryForList(
                "SELECT id FROM session_outbox "
                        + "WHERE (status = 'PENDING' AND next_attempt_at <= ?) "
                        + "OR (status = 'SENDING' AND locked_at <= ?) "
                        + "ORDER BY id LIMIT ?",
                Long.class,
                timestamp(now),
                timestamp(staleBefore),
                batchSize);
        List<OutboxEvent> claimed = new ArrayList<>();
        for (Long id : candidateIds) {
            int updated = jdbcTemplate.update(
                    "UPDATE session_outbox SET status = 'SENDING', locked_by = ?, locked_at = ? "
                            + "WHERE id = ? AND ((status = 'PENDING' AND next_attempt_at <= ?) "
                            + "OR (status = 'SENDING' AND locked_at <= ?))",
                    owner,
                    timestamp(now),
                    id,
                    timestamp(now),
                    timestamp(staleBefore));
            if (updated == 1) {
                findById(id).ifPresent(claimed::add);
            }
        }
        return claimed;
    }

    @Override
    public void markSent(long id, String owner, Instant sentAt) {
        requireOwnedUpdate(jdbcTemplate.update(
                "UPDATE session_outbox SET status = 'SENT', sent_at = ?, locked_by = NULL, locked_at = NULL, "
                        + "last_error_code = NULL, last_error_summary = NULL "
                        + "WHERE id = ? AND status = 'SENDING' AND locked_by = ?",
                timestamp(sentAt),
                id,
                owner));
    }

    @Override
    public void reschedule(
            long id,
            String owner,
            int attemptCount,
            Instant nextAttemptAt,
            String errorCode,
            String errorSummary) {
        requireOwnedUpdate(jdbcTemplate.update(
                "UPDATE session_outbox SET status = 'PENDING', attempt_count = ?, next_attempt_at = ?, "
                        + "locked_by = NULL, locked_at = NULL, last_error_code = ?, last_error_summary = ? "
                        + "WHERE id = ? AND status = 'SENDING' AND locked_by = ?",
                attemptCount,
                timestamp(nextAttemptAt),
                truncate(errorCode, 64),
                truncate(errorSummary, 512),
                id,
                owner));
    }

    @Override
    public void markDead(
            long id,
            String owner,
            int attemptCount,
            String errorCode,
            String errorSummary) {
        requireOwnedUpdate(jdbcTemplate.update(
                "UPDATE session_outbox SET status = 'DEAD', attempt_count = ?, locked_by = NULL, locked_at = NULL, "
                        + "last_error_code = ?, last_error_summary = ? "
                        + "WHERE id = ? AND status = 'SENDING' AND locked_by = ?",
                attemptCount,
                truncate(errorCode, 64),
                truncate(errorSummary, 512),
                id,
                owner));
    }

    private Optional<OutboxEvent> findById(long id) {
        List<OutboxEvent> events = jdbcTemplate.query(
                "SELECT * FROM session_outbox WHERE id = ?",
                this::mapRow,
                id);
        return events.stream().findFirst();
    }

    private OutboxEvent mapRow(ResultSet resultSet, int rowNumber) throws SQLException {
        return new OutboxEvent(
                resultSet.getLong("id"),
                resultSet.getString("producer"),
                resultSet.getString("event_id"),
                resultSet.getString("session_id"),
                resultSet.getLong("sequence_no"),
                resultSet.getString("schema_version"),
                SessionEventType.valueOf(resultSet.getString("event_type")),
                resultSet.getString("payload_json"),
                OutboxStatus.valueOf(resultSet.getString("status")),
                resultSet.getInt("attempt_count"),
                textToInstant(resultSet.getString("next_attempt_at")),
                resultSet.getString("locked_by"),
                textToInstant(resultSet.getString("locked_at")),
                resultSet.getString("last_error_code"),
                resultSet.getString("last_error_summary"),
                textToInstant(resultSet.getString("created_at")),
                textToInstant(resultSet.getString("sent_at")));
    }

    /**
     * 20260828 根因修复: outbox 时间列声明为 TEXT，历史数据存在多种格式
     * （epoch-millis 数字串 / 'yyyy-MM-dd HH:mm:ss[.SSS]' / ISO-8601）。
     * 原实现 rs.getTimestamp() 对个别格式抛 "Error parsing time stamp"，
     * 导致 claimBatch 在 mapRow 处炸掉、事件永久卡 SENDING（且异常日志
     * 曾被 RedactingLogFilter 吞掉而不可见）。此方法容错解析全部历史格式。
     */
    private static Instant textToInstant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String v = raw.trim();
        // 纯数字 -> epoch millis（由 setTimestamp 写入的存储形态）
        if (v.chars().allMatch(Character::isDigit)) {
            try {
                return Instant.ofEpochMilli(Long.parseLong(v));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        // ISO-8601 (含 T)
        try {
            return Instant.parse(v);
        } catch (Exception ignored) {
            // fall through
        }
        // 'yyyy-MM-dd HH:mm:ss[.SSS]' (sqlite TEXT 常见形态, 按 UTC)
        try {
            String iso = v.replace(' ', 'T') + (v.length() <= 19 ? "Z" : (v.endsWith("Z") ? "" : "Z"));
            return Instant.parse(iso);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void requireOwnedUpdate(int updateCount) {
        if (updateCount != 1) {
            throw new IllegalStateException("Outbox state changed without dispatcher ownership");
        }
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }
}
