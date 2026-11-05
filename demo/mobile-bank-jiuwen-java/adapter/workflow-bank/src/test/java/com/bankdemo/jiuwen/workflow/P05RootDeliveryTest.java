package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.spec.spi.ServeInputSettlementReceipt;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Root 裁定回执负控：回执缺失、持久化失败、SSE 写失败三条，
 * 各自断言不会写出与原裁定冲突的 Root 终态，且墙钟/单调时钟不互相冒名。
 */
class P05RootDeliveryTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path temp;

    private static P05EvidenceJournal.Turn base(String status) {
        return new P05EvidenceJournal.Turn("s1", "t1", "r1", "tr1", null,
                status, null, 0L, null, null, null);
    }

    private Path dir() {
        return temp.resolve("s1").resolve("r1");
    }

    @Test
    void missingReceiptDoesNotWriteRootTerminal() throws Exception {
        var confirmedCalls = new AtomicInteger();
        var unconfirmedCalls = new AtomicInteger();
        var unconfirmedReason = new java.util.concurrent.atomic.AtomicReference<String>();
        var result = P05RootDelivery.deliver(root -> null,
                WorkflowInputBoundary.completed("s1", "ok"), new P05RootDelivery.Transport() {
                    @Override
                    public void confirmed() {
                        confirmedCalls.incrementAndGet();
                    }

                    @Override
                    public void unconfirmed(String reason) {
                        unconfirmedCalls.incrementAndGet();
                        unconfirmedReason.set(reason);
                    }
                });
        P05RootDelivery.record(P05EvidenceJournal.of(temp), base("completed"), result);

        assertThat(result.stage()).isEqualTo(P05RootDelivery.Stage.UNSETTLED);
        assertThat(Files.exists(dir().resolve("root-terminal.json"))).isFalse();
        assertThat(Files.exists(dir().resolve("timeline.json"))).isFalse();
        JsonNode reason = MAPPER.readTree(Files.readString(dir().resolve("settlement-unavailable.json")))
                .path("events").get(0);
        assertThat(reason.path("reason").asText()).isEqualTo("receipt_missing");
        assertThat(reason.path("requested_root_status").asText()).isEqualTo("completed");
        // 回执缺失：不得触发成功终态发送（COMPLETE/outcome=completed 的唯一写出点），只发未确认语义。
        assertThat(confirmedCalls.get()).isZero();
        assertThat(unconfirmedCalls.get()).isEqualTo(1);
        assertThat(unconfirmedReason.get()).isEqualTo("receipt_missing");
    }

    @Test
    void persistenceFailureDoesNotWriteFailedTerminal() throws Exception {
        var confirmedCalls = new AtomicInteger();
        var unconfirmedCalls = new AtomicInteger();
        var result = P05RootDelivery.deliver(root -> {
            throw new IllegalStateException("outbox unavailable");
        }, WorkflowInputBoundary.failed("s1"), new P05RootDelivery.Transport() {
            @Override
            public void confirmed() {
                confirmedCalls.incrementAndGet();
            }

            @Override
            public void unconfirmed(String reason) {
                unconfirmedCalls.incrementAndGet();
            }
        });
        P05RootDelivery.record(P05EvidenceJournal.of(temp), base("failed"), result);

        assertThat(result.stage()).isEqualTo(P05RootDelivery.Stage.SETTLEMENT_FAILED);
        assertThat(result.settled()).isFalse();
        assertThat(Files.exists(dir().resolve("root-terminal.json"))).isFalse();
        JsonNode reason = MAPPER.readTree(Files.readString(dir().resolve("settlement-unavailable.json")))
                .path("events").get(0);
        assertThat(reason.path("reason").asText()).isEqualTo("persistence_failed");
        assertThat(reason.path("requested_root_status").asText()).isEqualTo("failed");
        // 结算抛错：成功终态写出点一次都不许触发；只走未确认通道。
        assertThat(confirmedCalls.get()).isZero();
        assertThat(unconfirmedCalls.get()).isEqualTo(1);
    }

    @Test
    void sseWriteFailureKeepsConfirmedRootStatusAndRecordsTransport() throws Exception {
        var receipt = new ServeInputSettlementReceipt("evt-root-1", 7L);
        var unconfirmedCalls = new AtomicInteger();
        var result = P05RootDelivery.deliver(root -> receipt,
                WorkflowInputBoundary.completed("s1", "ok"), new P05RootDelivery.Transport() {
                    @Override
                    public void confirmed() throws Exception {
                        throw new IOException("client gone");
                    }

                    @Override
                    public void unconfirmed(String reason) {
                        // 已结算后传输失败不得降级成失败/未确认终态。
                        unconfirmedCalls.incrementAndGet();
                    }
                });
        P05RootDelivery.record(P05EvidenceJournal.of(temp), base("completed"), result);

        assertThat(result.stage()).isEqualTo(P05RootDelivery.Stage.TRANSPORT_FAILED);
        assertThat(result.settled()).isTrue();
        assertThat(result.transportFailure()).isInstanceOf(IOException.class);
        assertThat(unconfirmedCalls.get()).isZero();

        JsonNode root = MAPPER.readTree(Files.readString(dir().resolve("root-terminal.json")))
                .path("events").get(0);
        assertThat(root.path("status").asText()).isEqualTo("completed");
        assertThat(root.path("receipt_event_id").asText()).isEqualTo("evt-root-1");
        assertThat(root.path("receipt_sequence").asLong()).isEqualTo(7L);

        JsonNode timeline = MAPPER.readTree(Files.readString(dir().resolve("timeline.json")));
        JsonNode attempt = timeline.path("turns").get(0).path("attempts");
        assertThat(attempt.isEmpty()).isTrue();

        JsonNode transport = MAPPER.readTree(Files.readString(dir().resolve("transport-failure.json")))
                .path("events").get(0);
        assertThat(transport.path("stage").asText()).isEqualTo("sse_write");
        assertThat(transport.path("root_status").asText()).isEqualTo("completed");
    }

    @Test
    void wallClockAndMonotonicStayIndependentFields() throws Exception {
        var receipt = new ServeInputSettlementReceipt("evt-root-2", 9L);
        var result = new P05RootDelivery.Result(P05RootDelivery.Stage.DELIVERED, receipt,
                new P05EvidenceJournal.ClockStamp(1_760_000_000_000L, 42L),
                new P05EvidenceJournal.ClockStamp(1_760_000_000_500L, 77L), null);
        P05RootDelivery.record(P05EvidenceJournal.of(temp), base("completed"), result);

        JsonNode root = MAPPER.readTree(Files.readString(dir().resolve("root-terminal.json")))
                .path("events").get(0);
        assertThat(root.path("at_ms").asLong()).isEqualTo(1_760_000_000_000L);
        assertThat(root.path("monotonic_ms").asLong()).isEqualTo(42L);
        assertThat(root.path("clock_domain").asText()).isEqualTo("server");
    }
}
