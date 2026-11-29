package com.bankdemo.jiuwen.workflow;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowTurnLogTest {
    @Test
    void onlyValidSampledRequestEmitsTheGovernedRecord() {
        List<LogRecordData> records = new ArrayList<>();
        try (var logs = SdkLoggerProvider.builder()
                     .addLogRecordProcessor(SimpleLogRecordProcessor.create(capture(records))).build();
             var sampled = SdkTracerProvider.builder().setSampler(Sampler.alwaysOn()).build();
             var dropped = SdkTracerProvider.builder().setSampler(Sampler.alwaysOff()).build()) {
            var observer = new WorkflowTurnLog(logs, WorkflowBankApplication.PRODUCER);
            String turn = UUID.randomUUID().toString();
            String request = UUID.randomUUID().toString();
            Span active = sampled.get("sampled").spanBuilder("workflow.input").setParent(Context.root()).startSpan();
            Span unsampled = dropped.get("dropped").spanBuilder("workflow.input").setParent(Context.root()).startSpan();
            try {
                assertThat(unsampled.getSpanContext().isValid()).isTrue();
                assertThat(unsampled.getSpanContext().isSampled()).isFalse();
                observer.observed(Span.getInvalid(), turn, request);
                observer.observed(null, turn, request);
                observer.observed(unsampled, turn, request);
                observer.observed(active, turn, "forged-request");
                assertThat(records).isEmpty();

                observer.observed(active, turn, request);
                assertThat(records).singleElement().satisfies(record -> {
                    assertThat(record.getSpanContext()).isEqualTo(active.getSpanContext());
                    assertThat(record.getEventName()).isEqualTo("workflow.turn.observed");
                    assertThat(record.getBodyValue().asString()).isEqualTo("workflow.turn.observed");
                    assertThat(record.getAttributes()).isEqualTo(Attributes.of(
                            AttributeKey.stringKey("turn.id"), turn, AttributeKey.stringKey("request.id"), request));
                });
                assertThatThrownBy(() -> new WorkflowTurnLog(logs, "wrong-producer"))
                        .hasMessage("WORKFLOW_LOG_PRODUCER_MISMATCH");
            } finally {
                active.end();
                unsampled.end();
            }
        }
    }

    private static LogRecordExporter capture(List<LogRecordData> records) {
        return new LogRecordExporter() {
            @Override
            public CompletableResultCode export(Collection<LogRecordData> batch) {
                records.addAll(batch);
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode flush() {
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode shutdown() {
                return CompletableResultCode.ofSuccess();
            }
        };
    }

    @Test
    void failedTurnEmitsOneContentFreeRecordWithTheActualRequestIdentity() {
        List<LogRecordData> records = new ArrayList<>();
        try (var logs = SdkLoggerProvider.builder().addLogRecordProcessor(SimpleLogRecordProcessor.create(capture(records))).build();
             var traces = SdkTracerProvider.builder().build()) {
            var root = traces.get("test").spanBuilder("workflow.input").startSpan();
            var unrelated = traces.get("test").spanBuilder("other.input").startSpan();
            String turn = UUID.randomUUID().toString();
            String requestId = UUID.randomUUID().toString();
            var request = new WorkflowRequestContext(WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER,
                    "sfailurecase", turn, OwnedSpanContexts.with(Context.root(), root));
            try {
                var observer = new WorkflowTurnLog(logs, WorkflowBankApplication.PRODUCER);
                observer.failed(unrelated, request, requestId);
                assertThat(records).isEmpty();
                long before = java.time.Instant.now().toEpochMilli();
                observer.failed(root, request, requestId);
                assertThat(records).singleElement().satisfies(record -> {
                    assertThat(record.getSpanContext()).isEqualTo(root.getSpanContext());
                    assertThat(record.getEventName()).isEqualTo("workflow.turn.failed");
                    assertThat(record.getBodyValue().asString()).isEqualTo("workflow.turn.failed");
                    assertThat(record.getAttributes().get(AttributeKey.stringKey("session.id"))).isEqualTo("sfailurecase");
                    assertThat(record.getAttributes().get(AttributeKey.stringKey("turn.id"))).isEqualTo(turn);
                    assertThat(record.getAttributes().get(AttributeKey.stringKey("request.id"))).isEqualTo(requestId);
                    assertThat(record.getTimestampEpochNanos() / 1_000_000).isGreaterThanOrEqualTo(before);
                    assertThat(record.getSeverity()).isEqualTo(io.opentelemetry.api.logs.Severity.ERROR);
                });
            } finally { root.end(); unrelated.end(); }
        }
    }
}
