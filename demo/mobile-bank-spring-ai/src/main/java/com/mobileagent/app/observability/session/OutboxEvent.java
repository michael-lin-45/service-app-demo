package com.mobileagent.app.observability.session;

import java.time.Instant;

public record OutboxEvent(
        long id,
        String producer,
        String eventId,
        String sessionId,
        long sequence,
        String schemaVersion,
        SessionEventType eventType,
        String payloadJson,
        OutboxStatus status,
        int attemptCount,
        Instant nextAttemptAt,
        String lockedBy,
        Instant lockedAt,
        String lastErrorCode,
        String lastErrorSummary,
        Instant createdAt,
        Instant sentAt) {

    public static OutboxEvent pending(SessionEvent event, String payloadJson, Instant createdAt) {
        return new OutboxEvent(
                0,
                event.producer(),
                event.eventId(),
                event.sessionId(),
                event.sequence(),
                event.schemaVersion(),
                event.eventType(),
                payloadJson,
                OutboxStatus.PENDING,
                0,
                createdAt,
                null,
                null,
                null,
                null,
                createdAt,
                null);
    }
}
