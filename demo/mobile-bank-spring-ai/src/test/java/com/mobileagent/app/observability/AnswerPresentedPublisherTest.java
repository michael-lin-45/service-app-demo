package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.observability.config.ObservabilityProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnswerPresentedPublisherTest {
    @Test
    void publishesAcceptedIdentityThroughTheServerEndpoint() throws Exception {
        var inbox = new LinkedBlockingQueue<Capture>();
        var receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/api/v1/business-events", request -> {
            try (request) {
                inbox.add(new Capture(request.getRequestMethod(),
                        request.getRequestHeaders().getFirst("Authorization"),
                        request.getRequestBody().readAllBytes()));
                byte[] receipt = "{\"code\":0}".getBytes(StandardCharsets.UTF_8);
                request.sendResponseHeaders(200, receipt.length);
                request.getResponseBody().write(receipt);
            }
        });
        receiver.start();
        try {
            var json = new ObjectMapper();
            var properties = new ObservabilityProperties();
            properties.session().setBackendUrl("http://127.0.0.1:" + receiver.getAddress().getPort());
            var publisher = new AnswerPresentedPublisher(json, properties, "test-server-token");
            var accepted = new BankTurnIdentity("accepted-session", "accepted-turn", null, null);
            publisher.publish(accepted, "ACCOUNT", null);
            publisher.publish(accepted, "ACCOUNT", null);

            var result = inbox.poll(5, TimeUnit.SECONDS);
            var replay = inbox.poll(5, TimeUnit.SECONDS);
            assertNotNull(result);
            assertNotNull(replay);
            assertEquals("POST", result.method());
            assertEquals("Bearer test-server-token", result.authorization());
            var body = json.readTree(result.body());
            assertEquals("mbank_answer_presented", body.path("event_type").asText());
            assertEquals("mbank-demo", body.path("source").asText());
            assertEquals("mbank-demo", body.path("system_key").asText());
            assertEquals("mobile-ai-bank-agent", body.path("producer").asText());
            assertEquals("accepted-session", body.path("session_id").asText());
            assertEquals("accepted-turn", body.path("turn_id").asText());
            assertEquals(body.path("turn_id"), body.path("answer_id"));
            assertEquals("COMPLETED", body.path("answer_status").asText());
            assertEquals(body.path("event_id"), json.readTree(replay.body()).path("event_id"));
        } finally {
            receiver.stop(0);
        }
    }

    @Test
    void pageViewWaitsForTheTrustedPlatformReceipt() throws Exception {
        var json = new ObjectMapper();
        var inbox = new LinkedBlockingQueue<Capture>();
        var receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/api/v1/business-events", request -> {
            try (request) {
                var capture = new Capture(request.getRequestMethod(),
                        request.getRequestHeaders().getFirst("Authorization"),
                        request.getRequestBody().readAllBytes());
                inbox.add(capture);
                boolean accepted = json.readTree(capture.body()).path("eventId").asText().equals("visit-accepted");
                byte[] receipt = (accepted ? "{\"code\":0}" : "{\"code\":1}")
                        .getBytes(StandardCharsets.UTF_8);
                request.sendResponseHeaders(200, receipt.length);
                request.getResponseBody().write(receipt);
            }
        });
        receiver.start();
        try {
            var properties = new ObservabilityProperties();
            properties.session().setBackendUrl("http://127.0.0.1:" + receiver.getAddress().getPort());
            var publisher = new AnswerPresentedPublisher(json, properties, "test-server-token");

            var accepted = new AnswerPresentedPublisher.PageView(
                    "visit-accepted", "demo-user", "visit-session", "assistant");
            assertTrue(publisher.publishPageView(accepted).get(5, TimeUnit.SECONDS));

            var result = inbox.poll(5, TimeUnit.SECONDS);
            assertNotNull(result);
            assertEquals("POST", result.method());
            assertEquals("Bearer test-server-token", result.authorization());
            var body = json.readTree(result.body());
            assertEquals("mbank_page_view", body.path("eventType").asText());
            assertEquals("demo-page-visit", body.path("source").asText());
            assertEquals("visit-session", body.path("sessionId").asText());
            assertEquals("demo-user", body.path("userId").asText());
            assertEquals("assistant", body.path("page").asText());

            var rejected = new AnswerPresentedPublisher.PageView(
                    "visit-rejected", "demo-user", "visit-session", "assistant");
            assertFalse(publisher.publishPageView(rejected).get(5, TimeUnit.SECONDS));
        } finally {
            receiver.stop(0);
        }
    }

    private record Capture(String method, String authorization, byte[] body) {}
}
