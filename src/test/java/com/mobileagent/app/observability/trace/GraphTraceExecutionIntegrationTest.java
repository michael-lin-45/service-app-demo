package com.mobileagent.app.observability.trace;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.mobileagent.app.execution.GraphExecutionEngine;
import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.observability.ObservabilityMetrics;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GraphTraceExecutionIntegrationTest {

    private InMemorySpanExporter exporter;
    private SdkTracerProvider tracerProvider;
    private Tracer tracer;

    @BeforeEach
    void setUp() {
        exporter = InMemorySpanExporter.create();
        tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        tracer = tracerProvider.get("graph-execution-test");
    }

    @AfterEach
    void tearDown() {
        tracerProvider.close();
        exporter.close();
    }

    @Test
    void interruptBeforeDoesNotEmitSpanForNextNode() throws Exception {
        GraphTraceLifecycleListener listener = new GraphTraceLifecycleListener(tracer, "bank.transfer");
        CompiledGraph graph = transferFixture(listener);
        SubGraphRegistry registry = mock(SubGraphRegistry.class);
        when(registry.isStreamable("TRANSFER")).thenReturn(false);
        GraphExecutionEngine engine = new GraphExecutionEngine(
                registry,
                mock(ObservabilityMetrics.class),
                mock(MetricsRegistry.class));

        engine.executeGraph(
                graph,
                "TRANSFER",
                new HashMap<>(Map.of("_latestUserInput", "转账")),
                "trace-transfer-thread")
                .blockLast();

        List<SpanData> spans = exporter.getFinishedSpanItems();
        assertThat(spans).extracting(SpanData::getName)
                .contains(
                        "agent.graph.run bank.transfer",
                        "agent.graph.node extractParams",
                        "agent.graph.node paramRouter",
                        "gen_ai.chat fixture")
                .doesNotContain("agent.graph.node askReceiver")
                .doesNotContain("agent.graph.node executeTransfer");
        SpanData run = named(spans, "agent.graph.run bank.transfer");
        SpanData extract = named(spans, "agent.graph.node extractParams");
        SpanData atomic = named(spans, "gen_ai.chat fixture");
        assertThat(extract.getParentSpanId()).isEqualTo(run.getSpanId());
        assertThat(run.getAttributes().get(AttributeKey.stringKey("graph.outcome")))
                .isEqualTo("WAITING_USER");
        assertThat(atomic.getParentSpanId()).isEqualTo(extract.getSpanId());
    }

    private CompiledGraph transferFixture(GraphLifecycleListener listener) throws Exception {
        KeyStrategyFactory strategies = () -> {
            Map<String, KeyStrategy> result = new HashMap<>();
            result.put("_latestUserInput", new ReplaceStrategy());
            result.put("_question", new ReplaceStrategy());
            result.put("route", new ReplaceStrategy());
            return result;
        };
        StateGraph graph = new StateGraph(strategies)
                .addNode("extractParams", node_async(state -> {
                    Span atomic = tracer.spanBuilder("gen_ai.chat fixture").startSpan();
                    atomic.end();
                    return Map.of();
                }))
                .addNode("paramRouter", node_async(state -> Map.of(
                        "route", "ASK_RECEIVER",
                        "_question", "请问您要转给谁？")))
                .addNode("askReceiver", node_async(state -> Map.of()))
                .addNode("executeTransfer", node_async(state -> Map.of()))
                .addEdge(START, "extractParams")
                .addEdge("extractParams", "paramRouter")
                .addConditionalEdges(
                        "paramRouter",
                        state -> java.util.concurrent.CompletableFuture.completedFuture(
                                state.value("route", "ASK_RECEIVER")),
                        Map.of("ASK_RECEIVER", "askReceiver", "ALL_GOOD", "executeTransfer"))
                .addEdge("executeTransfer", END);
        return graph.compile(CompileConfig.builder()
                .saverConfig(SaverConfig.builder().register(new MemorySaver()).build())
                .interruptBefore("askReceiver")
                .withLifecycleListener(listener)
                .build());
    }

    private SpanData named(List<SpanData> spans, String name) {
        return spans.stream()
                .filter(span -> span.getName().equals(name))
                .findFirst()
                .orElseThrow();
    }
}
