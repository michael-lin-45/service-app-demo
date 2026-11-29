package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.rail.AgentCallbackEvent;
import com.openjiuwen.core.singleagent.rail.ToolBodyExecutionIdentity;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.bankdemo.jiuwen.result.meter.OtelNativeExecutionMeter;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.exporter.internal.marshal.Marshaler;
import io.opentelemetry.exporter.internal.otlp.metrics.MetricReusableDataMarshaler;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import io.opentelemetry.proto.metrics.v1.Sum;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.common.export.MemoryMode;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.data.MetricDataType;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkflowNativeRetryMetricOtlpTest {
    private static final String METRIC_NAME = "bank.jiuwen.tool.execution.count";
    private static final String TOOL_NAME = "run_balance_workflow";

    @TempDir
    Path tempDir;

    @Test
    void retryBodyOccurrencesAndSdkMetricShareOneCollectionBeforeOtlpDecode() throws Exception {
        var reader = InMemoryMetricReader.create();
        var provider = SdkMeterProvider.builder().registerMetricReader(reader).build();
        var meter = new OtelNativeExecutionMeter(provider.get("workflow-bank.retry-metric-test"),
                () -> true, () -> false, false);
        var metrics = new WorkflowAgentMetrics(null, meter);
        String sessionId = "retry-metric-session";
        var request = new WorkflowRequestContext("bank", "owner", sessionId,
                "retry-metric-turn", Context.root());
        var agent = new ReActAgent(AgentCard.builder().id("workflow-retry-metric-test")
                .name("readonly-workflow-bank").description("retry metric test").build());
        agent.configure(ReActAgentConfig.builder().maxIterations(4).promptTemplate(List.of(
                Map.of("role", "system", "content", "local retry metric test"))).build());

        var scope = metrics.bind(agent, request);
        var ledger = new WorkflowToolBodyLedger(32, metrics::toolBody);
        var bodyCalls = new AtomicInteger();
        var exceptionEvents = new AtomicInteger();
        var retryRequests = new AtomicInteger();
        Model model = mock(Model.class);
        when(model.invoke(org.mockito.ArgumentMatchers.<List<BaseMessage>>any(), any()))
                .thenReturn(completedFuture(toolCall("retry-metric-call")),
                        completedFuture(AssistantMessage.builder().content("done").build()));
        agent.setLlm(model);

        ToolCard card = ToolCard.builder().id(TOOL_NAME).name(TOOL_NAME)
                .description("local retry metric test")
                .inputParams(Map.of("type", "object", "properties", Map.of("account", Map.of("type", "string")),
                        "required", List.of("account"), "additionalProperties", false)).build();
        var tool = WorkflowAgentHost.observedTool(card, ledger, (arguments, kwargs) -> {
            if (bodyCalls.incrementAndGet() == 1) {
                throw new IllegalStateException("EXPECTED_FIRST_ATTEMPT_FAILURE");
            }
            return Map.of("status", "ok");
        }, scope.identity);
        agent.getAbilityManager().add(card);
        agent.getAbilityManager().registerSessionTool(sessionId, tool);
        agent.registerCallback(AgentCallbackEvent.ON_TOOL_EXCEPTION, callback -> {
            exceptionEvents.incrementAndGet();
            if (bodyCalls.get() == 1) {
                retryRequests.incrementAndGet();
                callback.requestRetry(0);
            }
            return null;
        }, 0).toCompletableFuture().join();

        try {
            var session = AgentSession.createAgentSession(sessionId,
                    Map.of("x-request-id", request.inputTurnId()), agent.getCard());
            try (var current = request.observationContext().makeCurrent()) {
                agent.invoke(Map.of("query", "local retry metric test"), session);
                scope.returned();
            }
        } catch (Throwable failure) {
            scope.threw(failure);
            throw failure;
        } finally {
            scope.close();
            metrics.exportActual(ledger, scope, request);
            agent.getAbilityManager().unregisterSessionTool(sessionId);
            agent.getAgentCallbackManager().clear(null);
        }

        assertThat(bodyCalls).hasValue(2);
        assertThat(exceptionEvents).hasValue(1);
        assertThat(retryRequests).hasValue(1);
        verify(model, times(2)).invoke(org.mockito.ArgumentMatchers.<List<BaseMessage>>any(), any());

        var events = ledger.snapshot();
        assertThat(events).extracting(WorkflowToolBodyLedger.Event::phase)
                .containsExactly(WorkflowToolBodyLedger.Phase.ENTER, WorkflowToolBodyLedger.Phase.THROW,
                        WorkflowToolBodyLedger.Phase.ENTER, WorkflowToolBodyLedger.Phase.RETURN);
        assertThat(ledger.pendingBodies()).isZero();
        assertThat(ledger.failedWrites()).isZero();
        assertThat(ledger.evidenceState()).isEqualTo("COMPLETE_LOCAL_WITNESS");
        assertThat(events.get(0).bodyOccurrenceId()).isNotEqualTo(events.get(2).bodyOccurrenceId());
        assertThat(events).allMatch(event -> event.identityState() == WorkflowToolBodyLedger.IdentityState.BOUND
                && event.identity() != null);

        ToolBodyExecutionIdentity first = events.get(0).identity();
        ToolBodyExecutionIdentity retry = events.get(2).identity();
        assertThat(first.invocationId()).isEqualTo(retry.invocationId());
        assertThat(first.toolCallId()).isEqualTo("retry-metric-call");
        assertThat(retry.toolCallId()).isEqualTo(first.toolCallId());
        assertThat(first.toolName()).isEqualTo(TOOL_NAME);
        assertThat(retry.toolName()).isEqualTo(TOOL_NAME);
        assertThat(first.retryIndex()).isZero();
        assertThat(retry.retryIndex()).isEqualTo(1);
        assertThat(first.executionOrdinal()).isZero();
        assertThat(retry.executionOrdinal()).isEqualTo(1);
        assertThat(metrics.lostObservations()).isZero();

        String runId = UUID.randomUUID().toString();
        String collectionId = UUID.randomUUID().toString();
        var collected = reader.collectAllMetrics();
        var toolMetrics = collected.stream().filter(metricData -> METRIC_NAME.equals(metricData.getName())).toList();
        assertThat(toolMetrics).hasSize(1);
        MetricData metricData = toolMetrics.get(0);
        assertThat(metricData.getType()).isEqualTo(MetricDataType.LONG_SUM);
        assertThat(metricData.getUnit()).isEqualTo("{call}");
        assertThat(metricData.getInstrumentationScopeInfo().getName()).isEqualTo("workflow-bank.retry-metric-test");
        var sumData = metricData.getLongSumData();
        assertThat(sumData.isMonotonic()).isTrue();
        assertThat(sumData.getAggregationTemporality()).isEqualTo(AggregationTemporality.CUMULATIVE);
        assertThat(sumData.getPoints()).hasSize(1);
        var sdkPoint = sumData.getPoints().iterator().next();
        assertThat(sdkPoint.getValue()).isEqualTo(2L);
        assertThat(sdkPoint.getAttributes().asMap()).containsOnlyKeys(AttributeKey.stringKey("tool_name"));
        assertThat(sdkPoint.getAttributes().get(AttributeKey.stringKey("tool_name"))).isEqualTo(TOOL_NAME);
        assertThat(sdkPoint.getStartEpochNanos()).isGreaterThan(0L);
        assertThat(sdkPoint.getEpochNanos()).isGreaterThanOrEqualTo(sdkPoint.getStartEpochNanos());

        var metricRecord = Map.ofEntries(
                Map.entry("runId", runId),
                Map.entry("collectionId", collectionId),
                Map.entry("metricName", metricData.getName()),
                Map.entry("unit", metricData.getUnit()),
                Map.entry("type", metricData.getType().name()),
                Map.entry("temporality", sumData.getAggregationTemporality().name()),
                Map.entry("monotonic", sumData.isMonotonic()),
                Map.entry("value", sdkPoint.getValue()),
                Map.entry("toolName", TOOL_NAME),
                Map.entry("startEpochNanos", sdkPoint.getStartEpochNanos()),
                Map.entry("epochNanos", sdkPoint.getEpochNanos()));
        var identityRecord = Map.of(
                "runId", runId,
                "collectionId", collectionId,
                "invocationId", first.invocationId(),
                "toolCallId", first.toolCallId(),
                "toolName", TOOL_NAME,
                "metricName", metricData.getName(),
                "metricValue", sdkPoint.getValue(),
                "occurrences", List.of(
                        Map.of("bodyOccurrenceId", events.get(0).bodyOccurrenceId(), "retryIndex", first.retryIndex(),
                                "executionOrdinal", first.executionOrdinal(), "terminal", "THROW"),
                        Map.of("bodyOccurrenceId", events.get(2).bodyOccurrenceId(), "retryIndex", retry.retryIndex(),
                                "executionOrdinal", retry.executionOrdinal(), "terminal", "RETURN")));
        Path metricPath = tempDir.resolve("metric-data.json");
        Path identityPath = tempDir.resolve("identity-ledger.json");
        Path protobufPath = tempDir.resolve("export-metrics-service-request.pb");
        var json = new ObjectMapper();
        json.writeValue(metricPath.toFile(), metricRecord);
        json.writeValue(identityPath.toFile(), identityRecord);
        var savedMetric = json.readTree(metricPath.toFile());
        var savedIdentity = json.readTree(identityPath.toFile());
        assertThat(savedMetric.path("runId").asText()).isEqualTo(savedIdentity.path("runId").asText());
        assertThat(savedMetric.path("collectionId").asText()).isEqualTo(savedIdentity.path("collectionId").asText());
        assertThat(savedIdentity.path("occurrences").size()).isEqualTo(2);
        assertThat(savedIdentity.path("metricValue").asLong()).isEqualTo(savedMetric.path("value").asLong());

        byte[] encoded = encodeWithOtlpExporter(metricData);
        verifyDecoded(encoded, metricData);
        Files.write(protobufPath, encoded);
        byte[] stored = Files.readAllBytes(protobufPath);
        assertThat(stored).containsExactly(encoded);
        verifyDecoded(stored, metricData);
        provider.close();
    }

    private static AssistantMessage toolCall(String id) {
        return AssistantMessage.builder().content("").toolCalls(List.of(
                ToolCall.builder().id(id).name(TOOL_NAME)
                        .arguments("{\"account\":\"salary\"}").index(0).build())).build();
    }

    private static byte[] encodeWithOtlpExporter(MetricData metricData) {
        AtomicReference<byte[]> bytes = new AtomicReference<>();
        var exporterMarshaler = new MetricReusableDataMarshaler(MemoryMode.REUSABLE_DATA,
                (Marshaler marshaler, Integer expectedSize) -> {
                    try {
                        assertThat(expectedSize).isEqualTo(1);
                        var output = new ByteArrayOutputStream();
                        marshaler.writeBinaryTo(output);
                        bytes.set(output.toByteArray());
                        return CompletableResultCode.ofSuccess();
                    } catch (IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                });
        assertThat(exporterMarshaler.export(List.of(metricData)).join(5, TimeUnit.SECONDS).isSuccess()).isTrue();
        assertThat(bytes.get()).isNotEmpty();
        return bytes.get();
    }

    private static void verifyDecoded(byte[] encoded,
            MetricData sdkMetric) throws Exception {
        var request = ExportMetricsServiceRequest.parseFrom(encoded);
        assertThat(request.getResourceMetricsCount()).isEqualTo(1);
        var resourceMetrics = request.getResourceMetrics(0);
        assertThat(resourceMetrics.getScopeMetricsCount()).isEqualTo(1);
        var scopeMetrics = resourceMetrics.getScopeMetrics(0);
        assertThat(scopeMetrics.getScope().getName()).isEqualTo(sdkMetric.getInstrumentationScopeInfo().getName());
        assertThat(scopeMetrics.getMetricsCount()).isEqualTo(1);
        Metric metric = scopeMetrics.getMetrics(0);
        assertThat(metric.getName()).isEqualTo(sdkMetric.getName());
        assertThat(metric.getUnit()).isEqualTo(sdkMetric.getUnit());
        assertThat(metric.getDataCase()).isEqualTo(Metric.DataCase.SUM);
        Sum sum = metric.getSum();
        assertThat(sum.getAggregationTemporality()).isEqualTo(
                io.opentelemetry.proto.metrics.v1.AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE);
        assertThat(sum.getIsMonotonic()).isTrue();
        assertThat(sum.getDataPointsCount()).isEqualTo(1);
        NumberDataPoint point = sum.getDataPoints(0);
        var sdkPoint = sdkMetric.getLongSumData().getPoints().iterator().next();
        assertThat(point.hasAsInt()).isTrue();
        assertThat(point.getAsInt()).isEqualTo(sdkPoint.getValue());
        assertThat(point.getStartTimeUnixNano()).isEqualTo(sdkPoint.getStartEpochNanos());
        assertThat(point.getTimeUnixNano()).isEqualTo(sdkPoint.getEpochNanos());
        assertThat(point.getAttributesList()).hasSize(1);
        assertThat(point.getAttributes(0).getKey()).isEqualTo("tool_name");
        assertThat(point.getAttributes(0).getValue().getStringValue()).isEqualTo(TOOL_NAME);
    }
}
