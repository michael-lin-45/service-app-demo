package com.mobileagent.app.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PurchaseFunnelPublisherTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void reloadsPendingStartAndAcceptedOrderAfterReceiverOutage(@TempDir Path directory) throws Exception {
        var received = new CopyOnWriteArrayList<JsonNode>();
        var available = new AtomicBoolean();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/purchase-flow", exchange -> handle(exchange, available, received));
        server.start();
        var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/purchase-flow");
        var issuer = ProductInteractionIssuer.fromConfiguration("test-system", "test-producer", "test-source",
                Base64.getEncoder().encodeToString(new byte[32]));
        try {
            String handle;
            Path startFile;
            Path completeFile;
            try (var sender = new PurchaseFunnelPublisher(endpoint, issuer, directory)) {
                assertThatThrownBy(() -> new PurchaseFunnelPublisher(endpoint, issuer, directory))
                        .isInstanceOf(java.nio.channels.OverlappingFileLockException.class);
                handle = sender.started("test-session", "start-turn", "FUND-1");
                assertThat(handle).isNotBlank();
                startFile = directory.resolve(handle + ".start.json");
                completeFile = directory.resolve(handle + ".complete.json");
                sender.accepted("test-session", "final-turn", "FUND-1", handle, "test-order");
                await(() -> !received.isEmpty());
                assertThat(startFile).exists();
                assertThat(completeFile).exists();
                assertThat(received).allMatch(event -> "started".equals(event.path("stage").asText()));
            }
            JsonNode initialStart = JSON.readTree(startFile.toFile());
            JsonNode initialCompletion = JSON.readTree(completeFile.toFile());
            received.clear();
            available.set(true);
            try (var sender = new PurchaseFunnelPublisher(endpoint, issuer, directory)) {
                Path delivered = directory.resolve(handle + ".complete.json.delivered");
                await(() -> Files.exists(delivered));
                assertThat(received).extracting(event -> event.path("stage").asText())
                        .containsExactly("started", "accepted");
                assertThat(received.get(0).path("occurredAt")).isEqualTo(initialStart.path("occurredAt"));
                assertThat(received.get(1).path("occurredAt")).isEqualTo(initialCompletion.path("occurredAt"));
                assertThat(received.get(1).path("flowId").asText()).isEqualTo("persisted-flow");
                assertThat(Files.exists(completeFile)).isFalse();
                sender.accepted("test-session", "other-turn", "FUND-1", handle, "other-order");
                assertThat(Files.exists(completeFile)).isFalse();
                assertThat(JSON.readTree(startFile.toFile()).path("flowId").asText()).isEqualTo("persisted-flow");
            }
        } finally {
            server.stop(0);
        }
    }

    private static void handle(HttpExchange exchange, AtomicBoolean available, CopyOnWriteArrayList<JsonNode> received)
            throws IOException {
        try (exchange) {
            var request = JSON.readTree(exchange.getRequestBody());
            String binding = request.path("binding").asText();
            String[] parts = binding.split(java.util.regex.Pattern.quote("."));
            received.add(JSON.readTree(Base64.getUrlDecoder().decode(parts[1])));
            byte[] body = "{\"data\":{\"flowId\":\"persisted-flow\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(available.get() ? 200 : 503, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(25);
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
