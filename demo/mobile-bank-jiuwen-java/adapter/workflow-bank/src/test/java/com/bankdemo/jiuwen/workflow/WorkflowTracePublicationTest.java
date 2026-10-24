package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.example.bankintent.agent.BankTools;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class WorkflowTracePublicationTest {
    @TempDir Path temp;

    @Test void tracingAndDurablePublicationObserveTheSameParentAndChildExecutions() throws Exception {
        var exported = java.util.Collections.synchronizedList(new ArrayList<SpanData>());
        SpanExporter exporter = new SpanExporter() {
            public CompletableResultCode export(Collection<SpanData> spans) { exported.addAll(spans); return CompletableResultCode.ofSuccess(); }
            public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
            public CompletableResultCode shutdown() { return CompletableResultCode.ofSuccess(); }
        };
        var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
        List<com.fasterxml.jackson.databind.JsonNode> delivered = new ArrayList<>();
        var publisher = new GraphPublisher((path, body) -> {
            if (path.endsWith("graph-runs")) delivered.add(new com.fasterxml.jackson.databind.ObjectMapper().readTree(body));
            return GraphReplies.reply(path, body, 200);
        }, "bank", "owner");
        var compiler = new WorkflowPlanCompiler(name -> BankTools.WEALTH_RECOMMEND.equals(name)
                ? BankTools.wealthRecommendation() : BankTools.balance(), BankWorkflowPlans::require);
        try (var tracer = ObservedGraphTracer.forProvider(provider);
             var pipeline = new WorkflowBankPipeline(temp.resolve("trace.db"), publisher, WorkflowBankSessions::newSession, tracer)) {
            pipeline.handle(compiler, BankWorkflowPlans.require(BankWorkflowPlans.WEALTH), Map.of("query", "低风险"),
                    new WorkflowRequestContext("bank", "owner", "admitted-session", "server-turn", Context.root()));
        }
        var runs = exported.stream().filter(row -> row.getName().equals("graph.run")).toList();
        var nodes = exported.stream().filter(row -> row.getName().startsWith("graph.node.")).toList();
        assertThat(runs).hasSize(2);
        assertThat(nodes).hasSize(10);
        assertThat(delivered).hasSize(2);
        assertThat(exported.stream().map(SpanData::getTraceId).distinct()).hasSize(1);
        for (var run : delivered) {
            var runSpan = runs.stream().filter(span -> run.path("runId").asText().equals(attr(span, "graph.run.id"))).findFirst().orElseThrow();
            assertThat(attr(runSpan, "session.id")).isEqualTo("admitted-session");
            assertThat(attr(runSpan, "input.turn.id")).isEqualTo("server-turn");
            for (var execution : run.path("executions")) {
                var node = nodes.stream().filter(span -> execution.path("executionId").asText().equals(attr(span, "graph.node.execution.id"))).findFirst().orElseThrow();
                assertThat(node.getParentSpanId()).isEqualTo(runSpan.getSpanId());
            }
        }
        var child = runs.stream().filter(row -> BankWorkflowPlans.WEALTH_CATALOG_CHILD.equals(attr(row, "graph.id"))).findFirst().orElseThrow();
        var actualSubNode = nodes.stream().filter(row -> "recommend_catalog".equals(attr(row, "graph.node.id"))).findFirst().orElseThrow();
        assertThat(child.getParentSpanId()).isEqualTo(actualSubNode.getSpanId());
    }

    private static String attr(SpanData data, String key) {
        return data.getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey(key));
    }
}
