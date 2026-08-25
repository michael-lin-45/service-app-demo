package com.mobileagent.app.observability.session;

import java.time.Instant;
import java.util.List;

public interface OutboxEventRepository {

    long nextSequence(String producer, String sessionId);

    void save(OutboxEvent event);

    List<OutboxEvent> claimBatch(
            String owner,
            Instant now,
            Instant staleBefore,
            int batchSize);

    void markSent(long id, String owner, Instant sentAt);

    void reschedule(
            long id,
            String owner,
            int attemptCount,
            Instant nextAttemptAt,
            String errorCode,
            String errorSummary);

    void markDead(
            long id,
            String owner,
            int attemptCount,
            String errorCode,
            String errorSummary);
}
