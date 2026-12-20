package com.mobileagent.app.observability.session;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HttpSessionEventTransportTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void postsSnakeCaseEventToTheVersionedIngestEndpoint() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        startServer(202, requestBody);
        HttpSessionEventTransport transport = new HttpSessionEventTransport(
                "http://127.0.0.1:" + server.getAddress().getPort(),
                new ObjectMapper().findAndRegisterModules(),
                Duration.ofSeconds(2));

        DeliveryResult result = transport.send(event());

        assertThat(result.successful()).isTrue();
        assertThat(requestBody.get())
                .contains("\"schema_version\":\"1.0\"")
                .contains("\"event_id\"")
                .doesNotContain("schemaVersion");
    }

    @Test
    void classifiesRetryableAndPermanentHttpFailures() throws Exception {
        startServer(500, new AtomicReference<>());
        HttpSessionEventTransport transport = transport();
        assertThat(transport.send(event()).permanentFailure()).isFalse();
        server.stop(0);

        startServer(400, new AtomicReference<>());
        transport = transport();
        assertThat(transport.send(event()).permanentFailure()).isTrue();
    }

    private HttpSessionEventTransport transport() {
        return new HttpSessionEventTransport(
                "http://127.0.0.1:" + server.getAddress().getPort(),
                new ObjectMapper().findAndRegisterModules(),
                Duration.ofSeconds(2));
    }

    private void startServer(int status, AtomicReference<String> requestBody) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/sessions/events", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
    }

    private SessionEvent event() {
        return SessionEvent.create(
                SessionEventType.TURN_COMPLETED,
                "session-http",
                "turn-http",
                "0123456789abcdef0123456789abcdef",
                null,
                null,
                "bank.transfer",
                "COMPLETED",
                null,
                Map.of("intent", "transfer"));
    }
}
