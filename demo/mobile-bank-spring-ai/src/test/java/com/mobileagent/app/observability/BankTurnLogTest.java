package com.mobileagent.app.observability;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemoryLogRecordExporter;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BankTurnLogTest {
    private static final String TRACE = "10000000000000000000000000000001";
    private static final String OTHER_TRACE = "20000000000000000000000000000002";
    private static final String SPAN = "1000000000000001";
    private static final String SESSION = "s7636d1ec2f00";
    private static final String MOBILE_TURN = "t-1796123482289-osx6tb";
    private final InMemoryLogRecordExporter exporter = InMemoryLogRecordExporter.create();
    private SdkLoggerProvider provider;

    @BeforeEach
    void setupLogsBridge() {
        GlobalOpenTelemetry.resetForTest();
        provider = SdkLoggerProvider.builder()
                .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                .build();
        OpenTelemetrySdk.builder().setLoggerProvider(provider).buildAndRegisterGlobal();
    }

    @AfterEach
    void closeLogsBridge() {
        provider.close();
        GlobalOpenTelemetry.resetForTest();
    }

    @Test
    void exportsOnlyAcceptedIdentityAndOriginalSpanWhenAnotherTraceIsCurrent() {
        Span accepted = span(TRACE, TraceFlags.getSampled());
        try (var ignored = span(OTHER_TRACE, TraceFlags.getSampled()).makeCurrent()) {
            BankTurnLog.observed(accepted, identity(SESSION, MOBILE_TURN));
            BankTurnLog.observed(accepted, identity(SESSION, "0b9068a2-a133-41e7-8fa3-9c01c0b903d8"));
            BankTurnLog.observed(accepted, identity("session-next", "turn-next"));
        }

        var records = exporter.getFinishedLogRecordItems();
        assertThat(records).hasSize(3).allSatisfy(record -> {
            assertThat(record.getSpanContext()).isEqualTo(accepted.getSpanContext());
            assertThat(record.getTimestampEpochNanos()).isPositive();
            assertThat(record.getBodyValue().asString()).isEqualTo("bank.turn.observed");
            assertThat(record.getInstrumentationScopeInfo().getName()).isEqualTo("mobilebank.spring.turn");
        });
        assertThat(records.get(0).getAttributes().asMap()).isEqualTo(Map.of(
                AttributeKey.stringKey("session.id"), SESSION,
                AttributeKey.stringKey("turn.id"), MOBILE_TURN));
        assertThat(records.get(1).getAttributes().get(AttributeKey.stringKey("turn.id")))
                .isEqualTo("0b9068a2-a133-41e7-8fa3-9c01c0b903d8");
        assertThat(records.get(2).getAttributes().asMap()).isEqualTo(Map.of(
                AttributeKey.stringKey("session.id"), "session-next",
                AttributeKey.stringKey("turn.id"), "turn-next"));
    }

    @Test
    void suppressesMissingMismatchedUnsampledAndUnsafeCorrelation() {
        Span accepted = span(TRACE, TraceFlags.getSampled());
        BankTurnLog.observed(accepted, null);
        BankTurnLog.observed(Span.getInvalid(), identity(SESSION, MOBILE_TURN));
        BankTurnLog.observed(span(TRACE, TraceFlags.getDefault()), identity(SESSION, MOBILE_TURN));
        BankTurnLog.observed(span(OTHER_TRACE, TraceFlags.getSampled()), identity(SESSION, MOBILE_TURN));
        BankTurnLog.observed(accepted, BankTurnIdentity.freezeAccepted(SESSION, MOBILE_TURN, TRACE, OTHER_TRACE));
        for (String id : List.of("", "line\nbreak", "a".repeat(129), "13812345678", "sk-unit-test-only-value")) {
            BankTurnLog.observed(accepted, identity(id, MOBILE_TURN));
            BankTurnLog.observed(accepted, identity(SESSION, id));
        }
        assertThat(exporter.getFinishedLogRecordItems()).isEmpty();
    }

    private static Span span(String trace, TraceFlags flags) {
        return Span.wrap(SpanContext.create(trace, SPAN, flags, TraceState.getDefault()));
    }

    private static BankTurnIdentity identity(String session, String turn) {
        return BankTurnIdentity.freezeAccepted(session, turn, TRACE, TRACE);
    }
}
