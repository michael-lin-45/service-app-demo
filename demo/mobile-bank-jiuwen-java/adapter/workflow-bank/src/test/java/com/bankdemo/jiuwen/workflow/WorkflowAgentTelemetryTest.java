package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.*;
import com.openjiuwen.example.bankintent.agent.BankTools;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.*;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.*;
import io.opentelemetry.sdk.common.CompletableResultCode;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class WorkflowAgentTelemetryTest {
    @TempDir Path temp;
    @Test void existingNativeOwnersExportActualModelAndToolCallsAlongsideWorkflowGraphs() throws Exception {
        var spans = Collections.synchronizedList(new ArrayList<SpanData>());
        var exporter = new SpanExporter() {
            public CompletableResultCode export(Collection<SpanData> values) { spans.addAll(values); return CompletableResultCode.ofSuccess(); }
            public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
            public CompletableResultCode shutdown() { return CompletableResultCode.ofSuccess(); }
        };
        var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
        Model model = mock(Model.class);
        when(model.invoke(org.mockito.ArgumentMatchers.<java.util.List<com.openjiuwen.core.foundation.llm.schema.BaseMessage>>any(), any()))
                .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(AssistantMessage.builder().content("").toolCalls(List.of(
                        ToolCall.builder().id("balance").name("run_balance_workflow").arguments("{}").index(0).build(),
                        ToolCall.builder().id("wealth").name("run_wealth_workflow").arguments("{\"query\":\"低风险\"}").index(1).build()))
                        .reasoningContent("private-raw-marker")
                        .usageMetadata(UsageMetadata.builder().inputTokens(687).outputTokens(37).totalTokens(724).modelName("probe").build())
                        .finishReason("tool_calls").build()),
                        java.util.concurrent.CompletableFuture.completedFuture(AssistantMessage.builder().content("done").build()));
        try (var tracer = ObservedGraphTracer.forProvider(provider);
             var pipeline = new WorkflowBankPipeline(temp.resolve("native.db"), new GraphPublisher((path, body) -> GraphReplies.reply(path, body, 200), "bank", "owner"), WorkflowBankSessions::newSession, tracer)) {
            var root = provider.get("input-test").spanBuilder("admitted-input").startSpan();
            var request = new WorkflowRequestContext("bank", "owner", "native-session", "native-turn", Context.root().with(root));
            var compiler = new WorkflowPlanCompiler(BankWorkflowTools::resolve, BankWorkflowPlans::require);
            new WorkflowAgentHost(pipeline, compiler, () -> model, tracer).execute("余额和理财", request);
            root.end();
        }
        var models = spans.stream().filter(s -> s.getName().startsWith("llm.")).toList();
        assertThat(models).hasSize(2);
        assertThat(attr(models.get(0), "ai.io.prompt")).contains("[SYSTEM]", "[USER]", "余额和理财").doesNotStartWith("sha256:");
        assertThat(attr(models.get(0), "ai.io.response")).contains("[TOOL] run_balance_workflow", "[TOOL] run_wealth_workflow");
        assertThat(attr(models.get(0), "gen_ai.completion")).contains("run_balance_workflow").doesNotContain("private-raw-marker");
        assertThat(models.get(0).getAttributes().get(io.opentelemetry.api.common.AttributeKey.longKey("gen_ai.usage.completion_tokens"))).isEqualTo(37L);
        assertThat(attr(models.get(0), "gen_ai.response.finish_reason")).isEqualTo("tool_calls");
        assertThat(attr(models.get(0), "gen_ai.response.model")).isEqualTo("probe");
        assertThat(attr(models.get(1), "ai.io.response")).contains("[ASSISTANT] done");
        verify(model, times(2)).invoke(org.mockito.ArgumentMatchers.<java.util.List<com.openjiuwen.core.foundation.llm.schema.BaseMessage>>any(), any());
        assertThat(spans.stream().filter(span -> "chat".equals(attr(span,"gen_ai.operation.name")))).hasSize(2);
        var tools = spans.stream().filter(span -> "execute_tool".equals(attr(span,"gen_ai.operation.name"))).toList();
        assertThat(tools).hasSize(2);
        for (var span : spans) {
            if (attr(span, "gen_ai.operation.name") != null) {
                assertThat(attr(span, "session.id")).isEqualTo("native-session");
                assertThat(attr(span, "input.turn.id")).isEqualTo("native-turn");
            }
        }
        assertThat(spans.stream().map(SpanData::getTraceId).distinct()).hasSize(1);
        var graphs = spans.stream().filter(span -> "graph.run".equals(span.getName())).toList();
        assertThat(graphs).hasSize(3);
        for (var graph : graphs) {
            if (attr(graph,"graph.parent.run.id") == null) assertThat(tools).anyMatch(tool -> tool.getSpanId().equals(graph.getParentSpanId()));
        }
        assertThat(com.openjiuwen.core.session.tracer.TracerHandlerRegistry.getAgentHandlers()).doesNotContainKey("workflow_bank_native_agent");
    }

    @Test void overlappingAgentRequestsNeverUseTheLastGloballyInitializedNativeTraceId() throws Exception {
        var spans = Collections.synchronizedList(new ArrayList<SpanData>());
        var provider = provider(spans);
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        var compiler = new WorkflowPlanCompiler(BankWorkflowTools::resolve);
        try (var tracer = ObservedGraphTracer.forProvider(provider);
             var pipeline = new WorkflowBankPipeline(temp.resolve("native-overlap.db"), new GraphPublisher((path, body) -> GraphReplies.reply(path, body, 200), "bank", "owner"), WorkflowBankSessions::newSession, tracer)) {
            var host = new WorkflowAgentHost(pipeline, compiler, () -> {
                Model model = mock(Model.class);
                var count = new java.util.concurrent.atomic.AtomicInteger();
                try {
                    when(model.invoke(org.mockito.ArgumentMatchers.<java.util.List<com.openjiuwen.core.foundation.llm.schema.BaseMessage>>any(), any())).thenAnswer(invocation -> {
                        if (count.incrementAndGet() == 1) {
                            barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                            return java.util.concurrent.CompletableFuture.completedFuture(
                                    AssistantMessage.builder().content("").toolCalls(List.of(ToolCall.builder().id("same-call-id")
                                    .name("run_balance_workflow").arguments("{}").index(0).build())).build());
                        }
                        return java.util.concurrent.CompletableFuture.completedFuture(AssistantMessage.builder().content("done").build());
                    });
                } catch (Exception invalid) { throw new IllegalStateException(invalid); }
                return model;
            }, tracer);
            var roots = new java.util.concurrent.ConcurrentHashMap<String,String>();
            var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                var futures = new ArrayList<java.util.concurrent.Future<?>>();
                for (int i = 0; i < 2; i++) {
                    final int index = i;
                    futures.add(pool.submit(() -> {
                        String session = "parallel-session-" + index;
                        var root = provider.get("input-test").spanBuilder("input-" + index).startSpan();
                        roots.put(session, root.getSpanContext().getTraceId());
                        try { return host.execute("余额", new WorkflowRequestContext("bank", "owner", session,
                                "parallel-turn-" + index, Context.root().with(root))); }
                        finally { root.end(); }
                    }));
                }
                for (var future : futures) future.get(20, java.util.concurrent.TimeUnit.SECONDS);
            } finally { pool.shutdownNow(); assertThat(pool.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue(); }
            var nativeSpans = spans.stream().filter(span -> attr(span,"gen_ai.operation.name") != null).toList();
            assertThat(nativeSpans.stream().filter(span -> "chat".equals(attr(span,"gen_ai.operation.name")))).hasSize(4);
            assertThat(nativeSpans.stream().filter(span -> "execute_tool".equals(attr(span,"gen_ai.operation.name")))).hasSize(2);
            var ids = new HashMap<String,String>();
            for (var span : nativeSpans) {
                String session = attr(span,"session.id");
                assertThat(span.getTraceId()).isEqualTo(roots.get(session));
                assertThat(attr(span,"input.turn.id")).isEqualTo(session.replace("session", "turn"));
                String nativeId = attr(span,"openjiuwen.trace.id");
                assertThat(nativeId).isNotBlank();
                assertThat(ids.putIfAbsent(nativeId, session)).satisfies(previous -> assertThat(previous == null || previous.equals(session)).isTrue());
            }
            assertThat(ids).hasSize(2);
        }
    }

    @Test void conflictingOwnerIsNotReplacedAndCloseDoesNotRemoveIt() {
        var foreign = mock(com.openjiuwen.core.session.tracer.TraceExtAgentHandler.class);
        var registry = com.openjiuwen.core.session.tracer.TracerHandlerRegistry.class;
        synchronized (registry) { com.openjiuwen.core.session.tracer.TracerHandlerRegistry.registerHandler("foreign-owner", foreign); }
        try (var tracer = ObservedGraphTracer.forProvider(provider(new ArrayList<>()))) {
            assertThatThrownBy(tracer::agentTelemetry).hasMessage("WORKFLOW_OTEL_OWNER_CONFLICT");
            assertThat(com.openjiuwen.core.session.tracer.TracerHandlerRegistry.getAgentHandlers().get("foreign-owner")).isSameAs(foreign);
        } finally {
            assertThat(com.openjiuwen.core.session.tracer.TracerHandlerRegistry.getAgentHandlers().get("foreign-owner")).isSameAs(foreign);
            com.openjiuwen.core.session.tracer.TracerHandlerRegistry.unregisterHandler("foreign-owner");
        }
    }

    private static SdkTracerProvider provider(List<SpanData> spans) {
        return SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(new SpanExporter() {
            public CompletableResultCode export(Collection<SpanData> values) { spans.addAll(values); return CompletableResultCode.ofSuccess(); }
            public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
            public CompletableResultCode shutdown() { return CompletableResultCode.ofSuccess(); }
        })).build();
    }
    private static String attr(SpanData span, String key) { return span.getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey(key)); }
}
