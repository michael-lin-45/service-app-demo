package com.mobileagent.app.observability.session;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record SessionEvent(
        String schemaVersion,
        String eventId,
        SessionEventType eventType,
        Instant occurredAt,
        String producer,
        String sessionId,
        String turnId,
        long sequence,
        String traceId,
        String graphRunId,
        String resumeOfGraphRunId,
        String graphId,
        String status,
        String payloadRef,
        Map<String, Object> safeProjection) {

    public static final String CURRENT_SCHEMA_VERSION = "1.0";
    public static final String SPRING_PRODUCT_RECEIPT_SCHEMA_VERSION = "1.2";
    public static final String SPRING_TRANSFER_RECEIPT_SCHEMA_VERSION = "1.3";
    public static final String DEFAULT_PRODUCER = "mobile-ai-bank-agent";

    public SessionEvent {
        safeProjection = safeProjection == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(safeProjection));
    }

    public static SessionEvent create(
            SessionEventType eventType,
            String sessionId,
            String turnId,
            String traceId,
            String graphRunId,
            String resumeOfGraphRunId,
            String graphId,
            String status,
            String payloadRef,
            Map<String, Object> safeProjection) {
        return create(CURRENT_SCHEMA_VERSION, UUID.randomUUID().toString(), eventType,
                sessionId, turnId, traceId, graphRunId, resumeOfGraphRunId, graphId, status, payloadRef, safeProjection);
    }

    public static SessionEvent createSpringProductReceipt(String sessionId, String turnId, String traceId,
            String graphId, String payloadRef, Map<String, Object> safeProjection) {
        return createTypedCompletion(SPRING_PRODUCT_RECEIPT_SCHEMA_VERSION, sessionId, turnId, traceId,
                graphId, payloadRef, safeProjection);
    }

    public static SessionEvent createSpringTransferReceipt(String sessionId, String turnId, String traceId,
            String graphId, Map<String, Object> safeProjection) {
        return createTypedCompletion(SPRING_TRANSFER_RECEIPT_SCHEMA_VERSION, sessionId, turnId, traceId,
                graphId, null, safeProjection);
    }

    private static SessionEvent createTypedCompletion(String schemaVersion, String sessionId, String turnId,
            String traceId, String graphId, String payloadRef, Map<String, Object> safeProjection) {
        String eventId = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
        return create(schemaVersion, eventId, SessionEventType.TURN_COMPLETED,
                sessionId, turnId, traceId, null, null, graphId, "COMPLETED", payloadRef, safeProjection);
    }

    private static SessionEvent create(String schemaVersion, String eventId, SessionEventType eventType,
            String sessionId, String turnId, String traceId, String graphRunId, String resumeOfGraphRunId,
            String graphId, String status, String payloadRef, Map<String, Object> safeProjection) {
        return new SessionEvent(
                schemaVersion,
                eventId,
                eventType,
                Instant.now(),
                DEFAULT_PRODUCER,
                normalizeRequired(sessionId, "sessionId"),
                normalizeOptional(turnId),
                0,
                normalizeOptional(traceId),
                normalizeOptional(graphRunId),
                normalizeOptional(resumeOfGraphRunId),
                normalizeOptional(graphId),
                normalizeOptional(status),
                normalizeOptional(payloadRef),
                safeProjection);
    }

    public SessionEvent withSequence(long assignedSequence) {
        if (assignedSequence < 1) {
            throw new IllegalArgumentException("assignedSequence must be positive");
        }
        return new SessionEvent(
                schemaVersion,
                eventId,
                eventType,
                occurredAt,
                producer,
                sessionId,
                turnId,
                assignedSequence,
                traceId,
                graphRunId,
                resumeOfGraphRunId,
                graphId,
                status,
                payloadRef,
                safeProjection);
    }

    private static String normalizeRequired(String value, String fieldName) {
        String normalized = normalizeOptional(value);
        if (normalized == null) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return normalized;
    }

    private static String normalizeOptional(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.trim();
        return normalized.isEmpty() ? null : normalized;
    }
}
