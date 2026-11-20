package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.spec.spi.ServeInputSettlementReceipt;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class P05ProviderAttemptsTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void keepsFallbackAttemptsSeparateAndBindsRootAndGatewayToFinalSuccess() throws Exception {
        Path root = Files.createTempDirectory("p05-provider-attempts-");
        var failed = new P05EvidenceJournal.ModelAttempt("a1", "provider-a/model-x", "FAILED",
                "http_status_503", 1_760_000_000_100L, 1_000_000L,
                1_760_000_000_140L, 41_000_000L, 40_000_000L);
        var succeeded = new P05EvidenceJournal.ModelAttempt("a2", "provider-b/model-y", "COMPLETED",
                "sse_done", 1_760_000_000_200L, 50_000_000L,
                1_760_000_000_260L, 111_000_000L, 61_000_000L);
        var turn = new P05EvidenceJournal.Turn("session-1", "turn-1", "request-1", "trace-1",
                "a2", "completed", "receipt-1", 1L,
                new P05EvidenceJournal.ClockStamp(1_760_000_000_300L, 120L),
                new P05EvidenceJournal.ClockStamp(1_760_000_000_320L, 140L), null,
                List.of(failed, succeeded));

        P05EvidenceJournal.of(root).recordTurn(turn);

        Path request = root.resolve("session-1").resolve("request-1");
        JsonNode timeline = MAPPER.readTree(Files.readString(request.resolve("timeline.json")));
        JsonNode attempts = timeline.path("turns").get(0).path("attempts");
        assertThat(attempts.size()).isEqualTo(2);
        assertParent(attempts.get(0).path("model_stream_end"));
        assertThat(attempts.get(0).path("attempt_id").asText()).isEqualTo("a1");
        assertThat(attempts.get(0).path("status").asText()).isEqualTo("failed");
        assertThat(attempts.get(0).path("reason").asText()).isEqualTo("http_status_503");
        assertThat(attempts.get(0).has("gateway_write")).isFalse();
        assertThat(attempts.get(1).path("attempt_id").asText()).isEqualTo("a2");
        assertThat(attempts.get(1).path("status").asText()).isEqualTo("completed");
        assertThat(attempts.get(1).path("model_stream_end").path("duration_nanos").asLong())
                .isEqualTo(61_000_000L);
        assertThat(attempts.get(1).path("model_stream_end").path("at_ms").asLong())
                .isEqualTo(1_760_000_000_260L);
        assertThat(attempts.get(1).has("gateway_write")).isTrue();

        JsonNode rootTerminal = MAPPER.readTree(Files.readString(request.resolve("root-terminal.json")))
                .path("events").get(0);
        assertParent(rootTerminal);
        assertThat(rootTerminal.path("attempt_id").asText()).isEqualTo("a2");
    }

    @Test
    void absentProviderAttemptsStayAbsent() throws Exception {
        Path root = Files.createTempDirectory("p05-provider-attempts-missing-");
        var turn = new P05EvidenceJournal.Turn("session-2", "turn-2", "request-2", null,
                null, "completed", "receipt-2", 2L,
                new P05EvidenceJournal.ClockStamp(1_760_000_000_400L, 240L), null, null);

        P05EvidenceJournal.of(root).recordTurn(turn);

        Path request = root.resolve("session-2").resolve("request-2");
        JsonNode timeline = MAPPER.readTree(Files.readString(request.resolve("timeline.json")));
        assertThat(timeline.path("turns").get(0).path("attempts").size()).isZero();
        JsonNode rootTerminal = MAPPER.readTree(Files.readString(request.resolve("root-terminal.json")))
                .path("events").get(0);
        assertThat(rootTerminal.has("attempt_id")).isFalse();
        assertThat(rootTerminal.has("trace_id")).isFalse();
    }

    @Test
    void settlementCopyRetainsProviderAttempts() {
        var attempts = List.of(new P05EvidenceJournal.ModelAttempt("a3", "provider/model", "FAILED",
                "http_status_503", 100L, 200L, 150L, 250L, 50L));
        var base = new P05EvidenceJournal.Turn("session-3", "turn-3", "request-3", "trace-3",
                "a3", "completed", null, 0L, null, null, null, attempts);
        var receipt = new ServeInputSettlementReceipt("receipt-3", 3L);
        var result = new P05RootDelivery.Result(P05RootDelivery.Stage.DELIVERED, receipt,
                new P05EvidenceJournal.ClockStamp(300L, 300L),
                new P05EvidenceJournal.ClockStamp(320L, 320L), null);

        P05EvidenceJournal.Turn settled = P05RootDelivery.settledTurn(base, result);

        assertThat(settled.receiptEventId()).isEqualTo("receipt-3");
        assertThat(settled.modelAttempts()).isEqualTo(attempts);
    }

    private static void assertParent(JsonNode event) {
        assertThat(event.path("session_id").asText()).isEqualTo("session-1");
        assertThat(event.path("turn_id").asText()).isEqualTo("turn-1");
        assertThat(event.path("request_id").asText()).isEqualTo("request-1");
        assertThat(event.path("trace_id").asText()).isEqualTo("trace-1");
    }
}
