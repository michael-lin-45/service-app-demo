package com.mobileagent.app.observability.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

@SpringJUnitConfig(OutboxTestConfiguration.class)
class TypedSessionAckTransportTest {
    private static final Instant NOW = Instant.parse("2026-08-25T04:00:00Z");
    private static final String EVENT = "4".repeat(64);
    private static final String OTHER_EVENT = "5".repeat(64);
    private static final ObjectMapper ACKS = new ObjectMapper();

    @Autowired SessionEventPublisher publisher;
    @Autowired OutboxEventRepository repository;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;

    private record Reply(int status, String body) { }
    private record Attempt(String path, String idempotencyKey, String body) { }

    private final List<Attempt> attempts = new CopyOnWriteArrayList<>();
    private HttpServer server;

    @BeforeEach
    void clearPrivateOutbox() {
        jdbc.update("DELETE FROM session_outbox");
        jdbc.update("DELETE FROM session_sequence");
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.2", "1.3"})
    void typedSingleAcceptsOnlyTheTwoApprovedTriples(String version) throws Exception {
        var transport = start(new Reply(202, ack(EVENT, "SESSION_EVENT_ACCEPTED", "ACCEPTED")),
                new Reply(200, ack(EVENT, "SESSION_EVENT_DUPLICATE", "DUPLICATE")));
        var event = event(version);
        assertThat(transport.send(event)).isEqualTo(DeliveryResult.success(202, "SESSION_EVENT_ACCEPTED"));
        assertThat(transport.send(event)).isEqualTo(DeliveryResult.success(200, "SESSION_EVENT_DUPLICATE"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidTypedAcks")
    void typedSingleRejectsUnboundOrAmbiguousSuccess(String scenario, int status, String body) throws Exception {
        var result = start(new Reply(status, body)).send(event("1.2"));
        assertThat(result).as(scenario).isEqualTo(DeliveryResult.permanentFailure(status, "SESSION_EVENT_INVALID_ACK"));
    }

    @Test
    void transferVersionRejectsA2xxForAnotherEvent() throws Exception {
        var result = start(new Reply(202, ack(OTHER_EVENT, "SESSION_EVENT_ACCEPTED", "ACCEPTED"))).send(event("1.3"));
        assertThat(result).isEqualTo(DeliveryResult.permanentFailure(202, "SESSION_EVENT_INVALID_ACK"));
    }

    private static Stream<Arguments> invalidTypedAcks() {
        var accepted = ack(EVENT, "SESSION_EVENT_ACCEPTED", "ACCEPTED");
        return Stream.of(
                Arguments.of("wrong event", 202, ack(OTHER_EVENT, "SESSION_EVENT_ACCEPTED", "ACCEPTED")),
                Arguments.of("missing event", 202, ACKS.createObjectNode().put("code", "SESSION_EVENT_ACCEPTED").toString()),
                Arguments.of("wrong event type", 202, accepted.replace(quoted(EVENT), "123")),
                Arguments.of("unknown code", 202, ack(EVENT, "SESSION_EVENT_OTHER", "ACCEPTED")),
                Arguments.of("unknown ingest status", 202, ack(EVENT, "SESSION_EVENT_ACCEPTED", "UNKNOWN")),
                Arguments.of("case mismatch", 202, ack(EVENT, "SESSION_EVENT_ACCEPTED", "accepted")),
                Arguments.of("accepted body with 200", 200, accepted),
                Arguments.of("duplicate body with 202", 202, ack(EVENT, "SESSION_EVENT_DUPLICATE", "DUPLICATE")),
                Arguments.of("no content", 204, ""),
                Arguments.of("empty 202", 202, ""),
                Arguments.of("malformed", 202, "{"),
                Arguments.of("trailing second JSON", 202, accepted + " {}"),
                Arguments.of("duplicate event id", 202, accepted.replace(quoted(EVENT),
                        quoted(OTHER_EVENT) + "," + quoted("event_id") + ":" + quoted(EVENT))),
                Arguments.of("oversized response", 202, accepted + " ".repeat(9000)),
                Arguments.of("batch response on single endpoint", 207, "[{}]"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.2", "1.3"})
    void quarantineStaysLegacySuccessButCannotMarkTypedOutboxSent(String version) throws Exception {
        var body = ack(EVENT, "SESSION_EVENT_QUARANTINED", "QUARANTINED");
        var transport = start(new Reply(422, body), new Reply(422, body), new Reply(422, body));
        assertThat(transport.send(event("1.0"))).isEqualTo(DeliveryResult.success(422, "SESSION_EVENT_QUARANTINED"));
        assertThat(transport.send(event("1.1"))).isEqualTo(DeliveryResult.success(422, "SESSION_EVENT_QUARANTINED"));
        publisher.publish(event(version));
        assertThat(dispatch(transport, NOW)).isEqualTo(1);
        assertThat(row()).containsEntry("STATUS", "DEAD").containsEntry("LAST_ERROR_CODE", "SESSION_EVENT_QUARANTINED");
        assertThat(row().get("SENT_AT")).isNull();
    }

    @Test
    void legacyEmptySuccessBodyStaysAccepted() throws Exception {
        var transport = start(new Reply(202, ""), new Reply(200, ""));
        assertThat(transport.send(event("1.0"))).isEqualTo(DeliveryResult.success(202, "SESSION_EVENT_ACCEPTED"));
        assertThat(transport.send(event("1.1"))).isEqualTo(DeliveryResult.success(200, "SESSION_EVENT_ACCEPTED"));
    }

    @Test
    void typedRetryableFailuresRemainRetryable() throws Exception {
        var transport = start(new Reply(429, ""), new Reply(503, ""));
        assertThat(transport.send(event("1.2"))).isEqualTo(DeliveryResult.transientFailure(429, "SESSION_EVENT_RETRYABLE"));
        assertThat(transport.send(event("1.2"))).isEqualTo(DeliveryResult.transientFailure(503, "SESSION_EVENT_RETRYABLE"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.2", "1.3"})
    void typedOutboxReplaysExactlyTheSameFrozenEventUntilExplicitDuplicateAck(String version) throws Exception {
        var transport = start(new Reply(503, ""), new Reply(200, ack(EVENT, "SESSION_EVENT_DUPLICATE", "DUPLICATE")));
        publisher.publish(event(version));
        var frozen = row();
        assertThat(dispatch(transport, NOW)).isEqualTo(1);
        assertThat(row()).containsEntry("STATUS", "PENDING").containsEntry("ATTEMPT_COUNT", 1);
        assertThat(dispatch(transport, NOW.plusSeconds(1))).isEqualTo(1);
        assertThat(dispatch(transport, NOW.plusSeconds(2))).isZero();
        assertThat(row()).containsEntry("STATUS", "SENT").containsEntry("EVENT_ID", EVENT)
                .containsEntry("SEQUENCE_NO", 1L).containsEntry("ATTEMPT_COUNT", 1)
                .containsEntry("PAYLOAD_JSON", frozen.get("PAYLOAD_JSON"));
        assertThat(attempts).containsExactly(
                new Attempt("/api/v1/sessions/events", "mobile-ai-bank-agent:" + EVENT, (String) frozen.get("PAYLOAD_JSON")),
                new Attempt("/api/v1/sessions/events", "mobile-ai-bank-agent:" + EVENT, (String) frozen.get("PAYLOAD_JSON")));
    }

    private int dispatch(HttpSessionEventTransport transport, Instant time) {
        var settings = new DispatcherSettings(10, 10, Duration.ofSeconds(1), Duration.ofMinutes(1), Duration.ofMinutes(1));
        return new SessionOutboxDispatcher(repository, transport, mapper, settings, Clock.fixed(time, ZoneOffset.UTC),
                "typed-ack-fixture").dispatchOnce();
    }

    private Map<String, Object> row() {
        return jdbc.queryForMap("SELECT * FROM session_outbox");
    }

    private HttpSessionEventTransport start(Reply... responses) throws IOException {
        var index = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/sessions/events", exchange -> {
            try (exchange) {
                String payload = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                attempts.add(new Attempt(exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders().getFirst("Idempotency-Key"), payload));
                var response = responses[index.getAndIncrement()];
                byte[] reply = response.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(response.status(), reply.length == 0 ? -1 : reply.length);
                if (reply.length != 0) {
                    exchange.getResponseBody().write(reply);
                }
            }
        });
        server.start();
        return new HttpSessionEventTransport("http://127.0.0.1:" + server.getAddress().getPort(), mapper,
                Duration.ofSeconds(2));
    }

    private static String ack(String id, String code, String status) {
        var envelope = ACKS.createObjectNode().put("code", code);
        envelope.putObject("data").put("event_id", id).put("ingest_status", status);
        return envelope.toString();
    }

    private static String quoted(String text) {
        return ACKS.getNodeFactory().textNode(text).toString();
    }

    private static SessionEvent event(String version) {
        Map<String, Object> projection = "1.3".equals(version)
                ? Map.of("business_result", Map.of("operations", List.of(Map.of(
                        "receipt", Map.of("amount", new BigDecimal("50.250000000000000000000123"))))))
                : Map.of("intent", "WEALTH_INTERPRET");
        return new SessionEvent(version, EVENT, SessionEventType.TURN_COMPLETED, NOW, "mobile-ai-bank-agent",
                "session-typed-ack", "turn-typed-ack", 0, "0123456789abcdef0123456789abcdef",
                null, null, "bank.wealth.interpret", "COMPLETED", null, projection);
    }
}
