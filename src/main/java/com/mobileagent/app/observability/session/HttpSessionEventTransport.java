package com.mobileagent.app.observability.session;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import com.fasterxml.jackson.databind.ObjectMapper;

public class HttpSessionEventTransport implements SessionEventTransport {

    private static final String INGEST_PATH = "/api/v1/sessions/events";

    private final HttpClient httpClient;
    private final URI ingestUri;
    private final ObjectMapper objectMapper;
    private final Duration requestTimeout;

    public HttpSessionEventTransport(
            String baseUrl,
            ObjectMapper objectMapper,
            Duration requestTimeout) {
        this(
                HttpClient.newBuilder().connectTimeout(requestTimeout).build(),
                baseUrl,
                objectMapper,
                requestTimeout);
    }

    HttpSessionEventTransport(
            HttpClient httpClient,
            String baseUrl,
            ObjectMapper objectMapper,
            Duration requestTimeout) {
        this.httpClient = httpClient;
        this.ingestUri = URI.create(stripTrailingSlash(baseUrl) + INGEST_PATH);
        this.objectMapper = objectMapper;
        this.requestTimeout = requestTimeout;
    }

    @Override
    public DeliveryResult send(SessionEvent event) throws Exception {
        String body = objectMapper.writeValueAsString(event);
        HttpRequest request = HttpRequest.newBuilder(ingestUri)
                .header("Content-Type", "application/json; charset=UTF-8")
                .header("Idempotency-Key", event.producer() + ":" + event.eventId())
                .timeout(requestTimeout)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
        return classify(response.statusCode());
    }

    private static DeliveryResult classify(int statusCode) {
        if (statusCode >= 200 && statusCode < 300) {
            return DeliveryResult.success(statusCode, "SESSION_EVENT_ACCEPTED");
        }
        if (statusCode == 422) {
            return DeliveryResult.success(statusCode, "SESSION_EVENT_QUARANTINED");
        }
        if (statusCode == 429 || statusCode >= 500) {
            return DeliveryResult.transientFailure(statusCode, "SESSION_EVENT_RETRYABLE");
        }
        return DeliveryResult.permanentFailure(statusCode, "SESSION_EVENT_REJECTED");
    }

    private static String stripTrailingSlash(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("Session event backend URL must not be blank");
        }
        String normalized = baseUrl.trim();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }
}
