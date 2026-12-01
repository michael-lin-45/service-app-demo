package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.observability.config.ObservabilityProperties;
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

    private CompletableFuture<Boolean> send(Map<String, Object> event) {
        try {
            var request = HttpRequest.newBuilder(URI.create(session.getBackendUrl().replaceAll("/+$", "")
                            + "/api/v1/business-events"))
                    .timeout(session.getRequestTimeout())
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(event)))
                    .build();
            return client.sendAsync(request, HttpResponse.BodyHandlers.ofString()).handle(this::receipt);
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
