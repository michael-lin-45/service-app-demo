package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.*;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemoryLogRecordExporter;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.api.trace.StatusCode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import static org.assertj.core.api.Assertions.*;

/** Actual Core, outbox, graph journal and OTel SDK; only external transports ACK locally. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class AccountQueryL2ObservationTest {
    @TempDir Path temporary;
    final ObjectMapper json = new ObjectMapper();
    @AfterEach void clear() { AccountTestDatabase.clear(); }

    @Test void oneActualZeroBalanceReadProducesBoundTraceSessionReceiptLogAndFourNodePath() throws Exception {
        AccountTestDatabase.install(AccountTestDatabase.seed(temporary, "0.00"));
        var spans = InMemorySpanExporter.create();
        var logs = InMemoryLogRecordExporter.create();
        var graphPosts = new ArrayList<Map<String, Object>>();
        var events = new ArrayList<JsonNode>();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spans)).build();
             var trace = ObservedGraphTracer.forProvider(provider);
             var logProvider = SdkLoggerProvider.builder().addLogRecordProcessor(SimpleLogRecordProcessor.create(logs)).build();
             var outbox = outbox(events);
             var pipeline = pipeline(trace, graphPosts)) {
            String session = "account-observation-session";
            var root = trace.inputSpan(session);
            var requestContext = OwnedSpanContexts.with(Context.root(), root);
            var input = WorkflowInputBoundary.open(WorkflowBankChatController.inputFactory(false, true, outbox), WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER,
                    session, "查一下我的账户余额", requestContext, root, true);
            var foreign = provider.get("foreign").spanBuilder("unrelated-thread-context").setNoParent().startSpan();
            WorkflowBankHandler.Result result;
            Instant callStartedAt = Instant.now();
            try (var wrongAmbient = foreign.makeCurrent()) {
                result = AccountQueryL2Observation.handle(pipeline, input.request(), "zh", provider.get("account-query-l2"),
                        logProvider.get("account-query-l2"));
            } finally { foreign.end(); }
            Instant callFinishedAt = Instant.now();
            assertThat(input.request().transferResultCapture().projection().state()).isEqualTo("AVAILABLE");
            var operations = input.request().transferResultCapture().projection().operations();
            assertThat(operations).hasSize(1);
            assertThat(operations.get(0).toolName()).isEqualTo("query_balance");
            assertThat(operations.get(0).receipt().keySet()).containsExactlyInAnyOrder("balance", "currency");
            assertThat(operations.get(0).receipt().get("balance")).isEqualTo(new java.math.BigDecimal("0.00"));
            input.settleDurably(WorkflowInputBoundary.completed(session, "余额查询已完成"));
            assertThat(outbox.retryPending(true, 10)).isEqualTo(1);
            root.end();
            assertThat(events).hasSize(1);
            JsonNode event = events.get(0);
            assertThat(event.path("session_id").asText()).isEqualTo(session);
            assertThat(event.path("turn_id").asText()).isEqualTo(input.request().inputTurnId());
            assertThat(event.path("trace_id").asText()).isEqualTo(root.getSpanContext().getTraceId());
            assertThat(event.path("safe_projection").path("business_result_state").asText()).isEqualTo("AVAILABLE");
            assertThat(event.path("safe_projection").path("business_result").path("operations").size()).isEqualTo(1);

            var l2 = spans.getFinishedSpanItems().stream().filter(s -> s.getName().equals("L2-BILL_ACCOUNT_QUERY")).findFirst().orElseThrow();
            var graph = spans.getFinishedSpanItems().stream().filter(s -> s.getName().equals("graph.run")).findFirst().orElseThrow();
            assertThat(l2.getTraceId()).isEqualTo(root.getSpanContext().getTraceId());
            assertThat(l2.getParentSpanId()).isEqualTo(root.getSpanContext().getSpanId());
            assertThat(l2.getStatus().getStatusCode()).isEqualTo(StatusCode.OK);
            assertThat(graph.getParentSpanId()).isEqualTo(l2.getSpanId());
            assertThat(graph.getAttributes().get(AttributeKey.stringKey("graph.definition")))
                    .isEqualTo(new String(WorkflowDefinitionExporter.canonicalBytes(AccountQueryL2Workflow.plan()), java.nio.charset.StandardCharsets.UTF_8));
            var nodes = spans.getFinishedSpanItems().stream().filter(s -> s.getName().startsWith("graph.node.")).toList();
            assertThat(nodes).hasSize(4);
            assertThat(nodes).allSatisfy(s -> {
                assertThat(s.getTraceId()).isEqualTo(l2.getTraceId());
                assertThat(s.getParentSpanId()).isEqualTo(graph.getSpanId());
                assertThat(s.getAttributes().get(AttributeKey.stringKey("session.id"))).isEqualTo(session);
                assertThat(s.getAttributes().get(AttributeKey.stringKey("input.turn.id"))).isEqualTo(input.request().inputTurnId());
            });
            assertThat(spans.getFinishedSpanItems()).noneSatisfy(s -> assertThat(s.getName()).startsWith("llm."));
            assertThat(logs.getFinishedLogRecordItems()).hasSize(1);
            var log = logs.getFinishedLogRecordItems().get(0);
            assertThat(log.getSpanContext().getTraceId()).isEqualTo(l2.getTraceId());
            assertThat(log.getSpanContext().getSpanId()).isEqualTo(l2.getSpanId());
            // The log uses Instant.now(); OTel span time may be anchored to a monotonic clock.
            // Bound the log with the same wall clock around this actual call, keeping span identity checks above.
            assertThat(log.getTimestampEpochNanos()).isPositive()
                    .isBetween(epochNanos(callStartedAt), epochNanos(callFinishedAt));
            assertThat(log.getAttributes().get(AttributeKey.stringKey("session.id"))).isEqualTo(session);
            assertThat(log.getAttributes().get(AttributeKey.stringKey("turn.id"))).isEqualTo(input.request().inputTurnId());
            assertThat(log.getBody().asString()).isEqualTo("bank.account.query.completed");
            assertThat(log.getAttributes().toString()).doesNotContain("1234", "ACC_SHEN", "查一下", "balance=");

            JsonNode topology = json.valueToTree(graphPosts.get(0).get("body"));
            JsonNode run = json.valueToTree(graphPosts.get(1).get("body"));
            assertThat(topology.path("definition").path("nodes").size()).isEqualTo(4);
            assertThat(topology.path("definition").path("edges").size()).isEqualTo(3);
            assertThat(run.path("contentHash").asText()).isEqualTo(WorkflowDefinitionExporter.planHash(AccountQueryL2Workflow.plan()));
            assertThat(run.path("runId").asText()).isEqualTo(result.runId());
            var executed = new ArrayList<String>();
            run.path("executions").forEach(row -> executed.add(row.path("nodeId").asText()));
            assertThat(executed).containsExactly("start", "query_balance", "format_balance", "end");
            for (int i = 1; i < executed.size(); i++)
                assertThat(run.path("executions").get(i).path("predecessorNodeId").asText()).isEqualTo(executed.get(i - 1));
            writeArtifact(Map.of("graphId", result.planId(), "definition", topology.path("definition"), "publication", run,
                    "sessionEvent", event, "traceId", l2.getTraceId(), "graphSpanId", graph.getSpanId(),
                    "sourceMode", "LOCAL_CORE_CONTRACT_NO_PLATFORM_HTTP",
                    "spans", traceRows(spans.getFinishedSpanItems(), l2.getTraceId())));
        }
    }

    @Test void sourceFailureCannotSettleACompletedSessionOrLeaveAnOkL2Span() throws Exception {
        System.setProperty(AccountTruthProvider.DB_PROPERTY, temporary.resolve("missing.db").toString());
        var spans = InMemorySpanExporter.create();
        var logs = InMemoryLogRecordExporter.create();
        var events = new ArrayList<JsonNode>();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spans)).build();
             var trace = ObservedGraphTracer.forProvider(provider);
             var logProvider = SdkLoggerProvider.builder().addLogRecordProcessor(SimpleLogRecordProcessor.create(logs)).build();
             var outbox = outbox(events);
             var pipeline = pipeline(trace, new ArrayList<>())) {
            String session = "account-failure-session";
            var root = trace.inputSpan(session);
            var input = WorkflowInputBoundary.open(WorkflowBankChatController.inputFactory(false, true, outbox), WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER,
                    session, "查余额", OwnedSpanContexts.with(Context.root(), root), root, true);
            Instant callStartedAt = Instant.now();
            var error = catchThrowableOfType(() -> AccountQueryL2Observation.handle(pipeline, input.request(), "zh",
                    provider.get("account-query-l2"), logProvider.get("account-query-l2")), AccountQueryL2Observation.Failure.class);
            Instant callFinishedAt = Instant.now();
            assertThat(error).isNotNull();
            assertThat(error.outcome()).isEqualTo("FAILED");
            assertThat(error.code()).isEqualTo(AccountTruthProvider.CODE_SOURCE_UNAVAILABLE);
            assertThat(input.request().transferResultCapture().projection().operations()).hasSize(1);
            assertThat(input.request().transferResultCapture().projection().operations().get(0).outcome()).isEqualTo("FAILED");
            input.settleDurably(WorkflowInputBoundary.failed(session));
            assertThat(outbox.retryPending(true, 10)).isEqualTo(1);
            root.end();
            assertThat(events.get(0).path("event_type").asText()).isEqualTo("TURN_FAILED");
            var l2 = spans.getFinishedSpanItems().stream().filter(s -> s.getName().equals("L2-BILL_ACCOUNT_QUERY")).findFirst().orElseThrow();
            assertThat(l2.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
            assertThat(l2.getAttributes().get(AttributeKey.stringKey("business.outcome"))).isEqualTo("FAILED");
            assertThat(logs.getFinishedLogRecordItems().get(0).getAttributes().get(AttributeKey.stringKey("business.outcome"))).isEqualTo("FAILED");
            var failureLog = logs.getFinishedLogRecordItems().get(0);
            assertThat(failureLog.getSpanContext().getTraceId()).isEqualTo(l2.getTraceId());
            assertThat(failureLog.getSpanContext().getSpanId()).isEqualTo(l2.getSpanId());
            assertThat(failureLog.getTimestampEpochNanos()).isPositive()
                    .isBetween(epochNanos(callStartedAt), epochNanos(callFinishedAt));
        }
    }

    private static long epochNanos(Instant value) {
        return Math.addExact(Math.multiplyExact(value.getEpochSecond(), 1_000_000_000L), value.getNano());
    }

    private SessionEventOutbox outbox(List<JsonNode> events) {
        return new SessionEventOutbox(temporary.resolve("events.db"), WorkflowBankApplication.PRODUCER,
                (id, producer, body) -> {
                    try { events.add(json.readTree(body)); } catch (Exception e) { throw new IllegalStateException(e); }
                    return new SessionEventTransport.DeliveryReceipt(SessionEventTransport.Disposition.ACCEPTED, id, null);
                }, Clock.systemUTC(), Duration.ZERO, Duration.ZERO);
    }

    private WorkflowBankPipeline pipeline(ObservedGraphTracer tracer, List<Map<String, Object>> posts) {
        return new WorkflowBankPipeline(temporary.resolve("graphs.db"), new GraphPublisher((path, body) -> {
            posts.add(Map.of("path", path, "body", json.readTree(body)));
            return GraphReplies.reply(path, body, 200);
        }, WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER), WorkflowBankSessions::newSession, tracer);
    }

    private void writeArtifact(Object value) throws Exception {
        String output = System.getProperty("account.l2.observation.artifact");
        if (output != null) Files.writeString(Path.of(output), json.writerWithDefaultPrettyPrinter().writeValueAsString(value));
    }

    private List<Map<String, Object>> traceRows(List<io.opentelemetry.sdk.trace.data.SpanData> spans, String traceId) {
        return spans.stream().filter(span -> traceId.equals(span.getTraceId())).map(span -> {
            Map<String, Object> attributes = new java.util.LinkedHashMap<>();
            span.getAttributes().forEach((key, value) -> attributes.put(key.getKey(), value));
            return Map.<String, Object>of("spanId", span.getSpanId(), "parentSpanId", span.getParentSpanId(),
                    "operationName", span.getName(), "startNanos", span.getStartEpochNanos(),
                    "endNanos", span.getEndEpochNanos(), "status", span.getStatus().getStatusCode().name(),
                    "attributes", attributes);
        }).toList();
    }
}
