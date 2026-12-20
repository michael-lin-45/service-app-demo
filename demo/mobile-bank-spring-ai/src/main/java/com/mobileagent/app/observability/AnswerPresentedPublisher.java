package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.observability.config.ObservabilityProperties;
import com.mobilebank.cohort.NativeTurnRoster;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Publishes the accepted answer identity used by the existing feedback endpoint. */
@Slf4j
@Component
public class AnswerPresentedPublisher {
    private static final String SYSTEM_KEY = "mbank-demo";

    private final HttpClient client = HttpClient.newHttpClient();
    private final ObjectMapper json;
    private final ObservabilityProperties.Session session;
    private final String token;

    public AnswerPresentedPublisher(ObjectMapper json, ObservabilityProperties properties,
                                    @Value("${OBS_INGEST_TOKEN:}") String token) {
        this.json = json;
        this.session = properties.session();
        this.token = token;
    }

    public void publish(BankTurnIdentity turn, String intent, String userId) {
        if (!session.isEnabled() || token.isBlank()
                || session.getBackendUrl() == null || session.getBackendUrl().isBlank()
                || turn.sessionId() == null || turn.sessionId().isBlank()
                || turn.turnId() == null || turn.turnId().isBlank()) {
            return;
        }
        var identity = SYSTEM_KEY + "\0" + turn.sessionId() + "\0" + turn.turnId();
        var event = new LinkedHashMap<String, Object>();
        event.put("event_id", "ap-" + UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)));
        event.put("event_type", "mbank_answer_presented");
        event.put("system_key", SYSTEM_KEY);
        event.put("producer", TRUSTED_PRODUCER);
        event.put("source", SYSTEM_KEY);
        event.put("session_id", turn.sessionId());
        event.put("turn_id", turn.turnId());
        event.put("answer_id", turn.turnId());
        event.put("answer_status", "COMPLETED");
        event.put("presentation_version", 1);
        event.put("intent", intent);
        event.put("user_id", userId);
        event.put("ts", Instant.now().toString());
        send(event);
    }

    public CompletableFuture<Boolean> publishPageView(PageView visit) {
        if (!session.isEnabled() || token.isBlank() || session.getBackendUrl() == null
                || session.getBackendUrl().isBlank() || visit == null) {
            return CompletableFuture.completedFuture(false);
        }
        var event = new LinkedHashMap<String, Object>();
        event.put("eventId", visit.eventId());
        event.put("userId", visit.userId());
        event.put("sessionId", visit.sessionId());
        event.put("page", visit.page());
        event.put("eventType", "mbank_page_view");
        event.put("systemKey", SYSTEM_KEY);
        event.put("producer", "mobile-ai-bank-agent");
        event.put("source", "demo-page-visit");
        event.put("channel", "app");
        return send(event);
    }

    public record PageView(String eventId, String userId, String sessionId, String page) { }

    public CompletableFuture<Boolean> publishSuggestionImpression(SuggestionImpression impression) {
        if (!session.isEnabled() || token.isBlank() || session.getBackendUrl() == null
                || session.getBackendUrl().isBlank() || impression == null) return CompletableFuture.completedFuture(false);
        var body = new LinkedHashMap<String, Object>(Map.of("eventId", "impression",
                "eventType", "mbank_suggestion_impression", "systemKey", SYSTEM_KEY,
                "producer", "mobile-ai-bank-agent", "channel", "app", "page", "chat"));
        body.put("sessionId", impression.sessionId());
        body.put("userId", impression.userId());
        body.put("suggestionId", impression.suggestionId());
        body.put("exposureId", impression.exposureId());
        return send(body);
    }

    public record SuggestionImpression(String sessionId, String userId, String suggestionId, String exposureId) { }

    public record SessionInterruption(String sessionId, String userId) { }

    public CompletableFuture<Boolean> publishSessionInterruption(SessionInterruption interruption) {
        if (!session.isEnabled() || token.isBlank() || session.getBackendUrl() == null
                || session.getBackendUrl().isBlank() || interruption == null
                || interruption.sessionId() == null || interruption.userId() == null) {
            return CompletableFuture.completedFuture(false);
        }
        return send(Map.of("eventId", "interruption", "eventType", "mbank_session_interrupted",
                "systemKey", SYSTEM_KEY, "producer", "mobile-ai-bank-agent", "channel", "app",
                "sessionId", interruption.sessionId(), "userId", interruption.userId()));
    }

    public CompletableFuture<Boolean> publishAcceptedQuestion(BankTurnIdentity turn, String userId,
            String suggestionId, String exposureId) {
        if (!session.isEnabled() || token.isBlank() || session.getBackendUrl() == null
                || session.getBackendUrl().isBlank() || userId == null
                || turn.sessionId() == null || turn.turnId() == null) {
            return CompletableFuture.completedFuture(false);
        }
        var event = new LinkedHashMap<String, Object>(Map.of("eventId", "question", "eventType", "mbank_question_submit", "systemKey", SYSTEM_KEY,
                "producer", "mobile-ai-bank-agent", "sessionId", turn.sessionId(), "turnId", turn.turnId(),
                "userId", userId, "channel", "app"));
        if (suggestionId != null && exposureId != null) {
            event.put("suggestionId", suggestionId);
            event.put("exposureId", exposureId);
        }
        return send(event);
    }

    public void publishTerminalOutcome(BankTurnIdentity turn, String userId, String result, String reason) {
        var event = new LinkedHashMap<String, Object>(Map.of(
                "eventId", "outcome", "eventType", "mbank_turn_outcome", "systemKey", SYSTEM_KEY,
                "producer", "mobile-ai-bank-agent", "sessionId", turn.sessionId(), "turnId", turn.turnId(),
                "userId", userId, "channel", "app", "result", result));
        if (reason != null) event.put("outcomeReason", reason);
        send(event);
    }

    /**
     * Settled-Turn Push (WP-6): one closed turn, sent exactly once at the technical terminal.
     *
     * <p>Carries the closure triple {@code (admitted_at, technical_outcome, inference_status)} so
     * RUN-016 / AGT-002 read the platform database instead of pulling this process's memory. A
     * replay after a restart is harmless: the platform keys it on {@code (systemKey, producer, turnId)}.</p>
     */
    public CompletableFuture<Boolean> publishSettledTurn(NativeTurnRoster.Settled settled) {
        if (!session.isEnabled() || token.isBlank()
                || session.getBackendUrl() == null || session.getBackendUrl().isBlank()
                || settled == null || settled.run() == null
                || settled.sourceSessionId() == null || settled.run().acceptedRunId() == null
                || settled.admittedAt() == null || settled.inference() == null) {
            return CompletableFuture.completedFuture(false);
        }
        String result = switch (settled.outcome()) {
            case SUCCESS -> "completed";
            case CANCELLED -> "cancelled";
            case FAILURE -> "error";
        };
        var event = new LinkedHashMap<String, Object>();
        event.put("event_id", "settled-" + UUID.nameUUIDFromBytes((settled.run().system() + "\0"
                + settled.run().producer() + "\0" + settled.run().acceptedRunId())
                .getBytes(StandardCharsets.UTF_8)));
        event.put("event_type", "mbank_turn_outcome");
        event.put("source", "settled-turn-push");
        event.put("system_key", settled.run().system());
        event.put("producer", settled.run().producer());
        event.put("session_id", settled.sourceSessionId());
        event.put("turn_id", settled.run().acceptedRunId());
        event.put("result", result);
        if ("error".equals(result)) event.put("outcome_reason", "UPSTREAM_ERROR");
        event.put("admitted_at", settled.admittedAt().toString());
        event.put("technical_outcome", settled.outcome().name());
        event.put("inference_status", settled.inference().name());
        event.put("channel", "app");
        event.put("ts", settled.settledAt() == null ? Instant.now().toString() : settled.settledAt().toString());
        return send(event);
    }

    private static final java.util.Set<String> PLACEHOLDER_USERS =
            java.util.Set.of("unknown", "未采集");

    /**
     * BFF proxy (WP-1): a browser interaction arriving through {@code POST /api/bank/track}.
     *
     * <p>System, producer and source are overwritten here — the platform trusts this machine
     * channel, so a client-supplied identity must never survive the hop. A placeholder
     * {@code userId} ({@code unknown} / {@code 未采集}) is dropped rather than stored.</p>
     */
    public CompletableFuture<Boolean> forwardTrustedBrowserEvent(Map<String, Object> payload, String userId) {
        if (!session.isEnabled() || token.isBlank()
                || session.getBackendUrl() == null || session.getBackendUrl().isBlank()
                || payload == null) {
            return CompletableFuture.completedFuture(false);
        }
        var event = new LinkedHashMap<String, Object>(payload);
        event.remove("systemKey");
        event.remove("system_key");
        event.remove("producer");
        event.put("system_key", SYSTEM_KEY);
        event.put("producer", TRUSTED_PRODUCER);
        event.put("source", "bff");
        event.put("channel", payload.getOrDefault("channel", "app"));
        if (event.get("event_id") == null && event.get("eventId") == null) {
            event.put("event_id", "bff-" + UUID.randomUUID());
        }
        removePlaceholderUser(event);
        if (userId == null || userId.isBlank()) {
            event.remove("user_id");
        } else {
            event.put("user_id", userId);
        }
        return send(event);
    }

    private static void removePlaceholderUser(Map<String, Object> event) {
        for (String key : new String[]{"user_id", "userId"}) {
            Object value = event.get(key);
            if (value instanceof String text
                    && PLACEHOLDER_USERS.contains(text.trim().toLowerCase(java.util.Locale.ROOT))) {
                event.remove(key);
            }
        }
    }

    /** The producer this stack owns; the platform resolves it back to {@code mbank-demo}. */
    static final String TRUSTED_PRODUCER = "mobile-ai-bank-agent";

    private CompletableFuture<Boolean> send(Map<String, Object> event) {
        try {
            var request = HttpRequest.newBuilder(URI.create(session.getBackendUrl().replaceAll("/+$", "")
                            + "/api/v1/business-events"))
                    .timeout(session.getRequestTimeout())
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(event)))
                    .build();
            try (Scope ignored = Context.root().makeCurrent()) {
                return client.sendAsync(request, HttpResponse.BodyHandlers.ofString()).handle(this::receipt);
            }
        } catch (Exception failure) {
            log.debug("Could not prepare bank business event: {}", failure.getClass().getSimpleName());
            return CompletableFuture.completedFuture(false);
        }
    }

    private boolean receipt(HttpResponse<String> response, Throwable failure) {
        if (failure != null) {
            log.debug("Bank business event delivery failed: {}", failure.getClass().getSimpleName());
            return false;
        }
        try {
            if (response.statusCode() == 200 && json.readTree(response.body()).path("code").asInt(-1) == 0) {
                return true;
            }
            log.debug("Bank business event rejected by platform, HTTP {}", response.statusCode());
        } catch (Exception invalidResponse) {
            log.debug("Invalid bank business event receipt");
        }
        return false;
    }
}
