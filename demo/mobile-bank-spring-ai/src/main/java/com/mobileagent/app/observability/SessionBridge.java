package com.mobileagent.app.observability;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import com.mobileagent.app.observability.payload.PayloadStore;
import com.mobileagent.app.observability.payload.SensitivePayload;
import com.mobileagent.app.observability.session.SafeSessionProjection;
import com.mobileagent.app.observability.session.SessionEvent;
import com.mobileagent.app.observability.session.SessionEventPublisher;
import com.mobileagent.app.observability.session.SessionEventType;
import lombok.extern.slf4j.Slf4j;

/**
 * Compatibility facade for existing chat callers.
 *
 * <p>The bridge performs only a local, transaction-aware Outbox publish. Network delivery is owned
 * by {@code SessionOutboxDispatcher}; raw request/response content is not logged and is not placed
 * into telemetry attributes.</p>
 */
@Slf4j
public class SessionBridge {

    private final SessionEventPublisher publisher;
    private final PayloadStore payloadStore;
    private final boolean productReceiptEnabled;
    private final boolean transferReceiptEnabled;

    public SessionBridge(SessionEventPublisher publisher) {
        this(publisher, null);
    }

    public SessionBridge(SessionEventPublisher publisher, PayloadStore payloadStore) {
        this(publisher, payloadStore, false);
    }

    public SessionBridge(SessionEventPublisher publisher, PayloadStore payloadStore, boolean productReceiptEnabled) {
        this(publisher, payloadStore, productReceiptEnabled, false);
    }

    public SessionBridge(SessionEventPublisher publisher, PayloadStore payloadStore, boolean productReceiptEnabled,
            boolean transferReceiptEnabled) {
        this.publisher = publisher;
        this.payloadStore = payloadStore;
        this.productReceiptEnabled = productReceiptEnabled;
        this.transferReceiptEnabled = transferReceiptEnabled;
    }

    public SpringProductReceipt.Capture captureProductReceipt(String attemptId) {
        return productReceiptEnabled ? new SpringProductReceipt.Capture(attemptId) : null;
    }

    public SpringTransferReceipt.Capture captureTransferReceipt(String attemptId) {
        return transferReceiptEnabled ? new SpringTransferReceipt.Capture(attemptId) : null;
    }

    public void reportSession(
            String sessionId,
            String userInput,
            String aiResponse,
            String intent,
            String agentPath,
            double confidence,
            long durationMs,
            int tokens,
            String traceId,
            String status,
            boolean reRouted,
            String originalQuery) {
        reportSession(
                sessionId, userInput, aiResponse, intent, agentPath, confidence,
                durationMs, tokens, traceId, status, reRouted, originalQuery, null);
    }

    public void reportSession(
            String sessionId,
            String userInput,
            String aiResponse,
            String intent,
            String agentPath,
            double confidence,
            long durationMs,
            int tokens,
            String traceId,
            String status,
            boolean reRouted,
            String originalQuery,
            String userId) {
        reportSession(
                sessionId, userInput, aiResponse, intent, agentPath, confidence,
                durationMs, tokens, traceId, status, reRouted, originalQuery, userId, null);
    }

    /**
     * Publish a turn using the client-generated turn id when one is available.
     * This keeps the UI answer id, answer_presented fact and server SessionTurn
     * on one identity; legacy callers may omit it and retain server generation.
     */
    public void reportSession(
            String sessionId,
            String userInput,
            String aiResponse,
            String intent,
            String agentPath,
            double confidence,
            long durationMs,
            int tokens,
            String traceId,
            String status,
            boolean reRouted,
            String originalQuery,
            String userId,
            String clientTurnId) {
        reportSession(sessionId, userInput, aiResponse, intent, agentPath, confidence,
                durationMs, tokens, traceId, status, reRouted, originalQuery, userId, clientTurnId, null);
    }

    public void reportSession(
            String sessionId, String userInput, String aiResponse, String intent, String agentPath,
            double confidence, long durationMs, int tokens, String traceId, String status,
            boolean reRouted, String originalQuery, String userId, String clientTurnId, String attemptId) {
        publishSession(sessionId, userInput, aiResponse, intent, agentPath, confidence, durationMs,
                tokens, traceId, status, reRouted, userId, clientTurnId, attemptId, null, null);
    }

    private void publishSession(
            String sessionId, String userInput, String aiResponse, String intent, String agentPath,
            double confidence, long durationMs, int tokens, String traceId, String status,
            boolean reRouted, String userId, String clientTurnId, String attemptId, SpringProductReceipt receipt,
            SpringTransferReceipt transferReceipt) {
        String normalizedSessionId = sessionId == null ? null : sessionId.trim();
        String turnId = clientTurnId == null || clientTurnId.isBlank()
                ? newTurnId() : clientTurnId.trim();
        boolean typedTransfer = transferReceipt != null;
        String payloadRef = typedTransfer ? null : storePayload(normalizedSessionId, turnId, userInput, aiResponse);
        try {
            Map<String, Object> projection = safeProjection(userInput, aiResponse, intent, agentPath,
                    confidence, durationMs, tokens, reRouted, userId, typedTransfer);
            if (attemptId != null) projection.put("attempt_id", attemptId);
            SessionEvent event;
            if (typedTransfer) {
                projection.put("business_result_state", "AVAILABLE");
                projection.put("business_result", transferReceipt.businessResult());
                event = SessionEvent.createSpringTransferReceipt(
                        normalizedSessionId, turnId, traceId, graphId(intent), projection);
            } else if (receipt != null) {
                projection.put("business_result_state", "AVAILABLE");
                projection.put("business_result", receipt.businessResult());
                event = SessionEvent.createSpringProductReceipt(
                        normalizedSessionId, turnId, traceId, graphId(intent), payloadRef, projection);
            } else {
                var eventType = "ERROR".equalsIgnoreCase(status)
                        ? SessionEventType.TURN_FAILED : SessionEventType.TURN_COMPLETED;
                event = SessionEvent.create(eventType, normalizedSessionId, turnId, traceId,
                        null, null, graphId(intent), status, payloadRef, projection);
            }
            publisher.publish(event);
        } catch (RuntimeException exception) {
            log.error(
                    "Session event local publish failed: errorType={}",
                    exception.getClass().getSimpleName());
        }
    }

    /** Freeze only keys already accepted by this request; never allocate an SSE-only id. */
    public BankTurnIdentity freezeAcceptedTurn(String sessionId, String acceptedTurnId,
            String eventTraceId, String actualRootTraceId) {
        return BankTurnIdentity.freezeAccepted(sessionId, acceptedTurnId, eventTraceId, actualRootTraceId);
    }

    /** Original finally still creates/publishes the event; these keys are not a delivery receipt. */
    public void reportFrozenSession(BankTurnIdentity identity, String userInput, String aiResponse,
            String intent, String agentPath, double confidence, long durationMs, Integer tokens,
            String status, boolean reRouted, String originalQuery, String userId, String attemptId) {
        reportFrozenSession(identity, userInput, aiResponse, intent, agentPath, confidence,
                durationMs, tokens, status, reRouted, originalQuery, userId, attemptId, null);
    }

    public void reportFrozenSession(BankTurnIdentity identity, String userInput, String aiResponse,
            String intent, String agentPath, double confidence, long durationMs, Integer tokens,
            String status, boolean reRouted, String originalQuery, String userId, String attemptId,
            SpringProductReceipt receipt) {
        boolean publishReceipt = productReceiptEnabled && receipt != null && receipt.belongsTo(attemptId)
                && identity.wireTraceId() != null && !reRouted && "COMPLETED".equals(status);
        publishSession(identity.sessionId(), userInput, aiResponse, intent, agentPath, confidence,
                durationMs, tokens, identity.traceId(), status, reRouted, userId,
                identity.turnId(), attemptId, publishReceipt ? receipt : null, null);
    }

    public void reportFrozenTransferSession(BankTurnIdentity identity, String userInput, String aiResponse,
            String intent, String agentPath, double confidence, long durationMs, int tokens,
            String status, boolean reRouted, String userId, String attemptId, SpringTransferReceipt receipt) {
        boolean publishReceipt = transferReceiptEnabled && receipt != null && receipt.belongsTo(attemptId)
                && identity.hasAcceptedKeys() && identity.wireTraceId() != null
                && !reRouted && "COMPLETED".equals(status);
        publishSession(identity.sessionId(), userInput, aiResponse, intent, agentPath, confidence,
                durationMs, tokens, identity.traceId(), status, reRouted, userId,
                identity.turnId(), attemptId, null, publishReceipt ? receipt : null);
    }

    private String storePayload(
            String sessionId,
            String turnId,
            String userInput,
            String aiResponse) {
        if (payloadStore == null) {
            return null;
        }
        try {
            return payloadStore.store(new SensitivePayload(
                    sessionId,
                    turnId,
                    userInput,
                    aiResponse,
                    "CONFIDENTIAL"));
        } catch (RuntimeException exception) {
            log.error(
                    "Session payload local store failed: errorType={}",
                    exception.getClass().getSimpleName());
            return null;
        }
    }

    private Map<String, Object> safeProjection(
            String userInput,
            String aiResponse,
            String intent,
            String agentPath,
            double confidence,
            long durationMs,
            int tokens,
            boolean reRouted,
            String userId, boolean typedTransfer) {
        Map<String, Object> projection = new LinkedHashMap<>();
        if (!typedTransfer) {
            projection.put("input_summary", SafeSessionProjection.sanitize(userInput));
            projection.put("output_summary", SafeSessionProjection.sanitize(aiResponse));
        }
        projection.put("intent", SafeSessionProjection.sanitize(intent));
        projection.put("agent_path", SafeSessionProjection.sanitize(agentPath));
        projection.put("confidence", confidence);
        projection.put("duration_ms", durationMs);
        projection.put("tokens", tokens);
        projection.put("rerouted", reRouted);
        projection.put("channel", "app");
        if (!typedTransfer && userId != null && !userId.isBlank()) {
            projection.put("user_id_token", userId.trim());
        }
        return projection;
    }

    private static String graphId(String intent) {
        if (intent == null || intent.isBlank()) {
            return "bank.chat";
        }
        return "bank." + intent.trim().toLowerCase(Locale.ROOT).replace('_', '.');
    }

    private static String newTurnId() {
        return "turn-" + UUID.randomUUID();
    }
}
