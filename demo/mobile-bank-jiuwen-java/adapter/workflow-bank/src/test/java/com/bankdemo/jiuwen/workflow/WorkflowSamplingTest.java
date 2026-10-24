package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.example.bankintent.agent.BankTools;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.*;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class WorkflowSamplingTest {
    @TempDir Path temp;
    @Test void samplingZeroExportsNoReplacementTraceButKeepsRealGraphAndInputFacts() throws Exception {
        var exported = Collections.synchronizedList(new ArrayList<SpanData>());
        List<String> paths = new ArrayList<>();
        List<String> events = new ArrayList<>();
        SpanExporter exporter = new SpanExporter() {
            public CompletableResultCode export(Collection<SpanData> values) { exported.addAll(values); return CompletableResultCode.ofSuccess(); }
            public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
            public CompletableResultCode shutdown() { return CompletableResultCode.ofSuccess(); }
        };
        try (var tracer = ObservedGraphTracer.withExporter(exporter, "sampling-owner", 0.0);
             var outbox = new SessionEventOutbox(temp.resolve("input.db"), "owner", (id, producer, body) -> {
                 events.add(body); return new SessionEventTransport.DeliveryReceipt(SessionEventTransport.Disposition.ACCEPTED, id, null);
             }, Clock.systemUTC(), Duration.ZERO, Duration.ZERO);
             var pipeline = new WorkflowBankPipeline(temp.resolve("graph.db"), new GraphPublisher((path, body) -> {
                 paths.add(path); return GraphReplies.reply(path, body, 200);
             }, "bank", "owner"), WorkflowBankSessions::newSession, tracer)) {
            var root = tracer.inputSpan("sampling-session");
            var input = WorkflowInputBoundary.open(new InputTurnBoundaryFactory("owner", outbox, Clock.systemUTC()),
                    "bank", "owner", "sampling-session", "查询余额", Context.root().with(root));
            var result = pipeline.handle(new WorkflowPlanCompiler(name -> BankTools.balance()),
                    BankWorkflowPlans.require(BankWorkflowPlans.BALANCE), Map.of("account", "工资卡"), input.request());
            input.complete(WorkflowBankChatController.render(result));
            root.end();
            assertThat(outbox.pendingCount()).isEqualTo(1);
            outbox.retryPending(true, 10);
        }
        assertThat(exported).isEmpty();
        assertThat(paths).containsExactly("/api/v1/graph-topologies", "/api/v1/graph-runs");
        assertThat(events).hasSize(1);
        var event = new com.fasterxml.jackson.databind.ObjectMapper().readTree(events.get(0));
        assertThat(event.path("event_type").asText()).isEqualTo("TURN_COMPLETED");
        assertThat(event.path("trace_id").asText()).matches("[0-9a-f]{32}");
    }
}
