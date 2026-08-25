package com.mobileagent.app.observability.trace;

import java.util.List;
import java.util.Map;

import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.RunnableConfig;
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

import static org.assertj.core.api.Assertions.assertThat;

class GraphTraceLifecycleListenerTest {

    private static final String CANARY = "RAW_GRAPH_STATE_CANARY";

    private InMemorySpanExporter exporter;
    private SdkTracerProvider tracerProvider;
    private Tracer tracer;
    private RunnableConfig runnableConfig;

    @BeforeEach
    void setUp() {
        exporter = InMemorySpanExporter.create();
        tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        tracer = tracerProvider.get("graph-trace-test");
        runnableConfig = RunnableConfig.builder().threadId("thread-transfer-1").build();
    }

    @AfterEach
    void tearDown() {
        tracerProvider.close();
        exporter.close();
    }

    @Test
    void emitsRunActualNodesAndAtomicCallAsAThreeLevelTreeWithoutGraphState() {
        GraphTraceLifecycleListener listener = new GraphTraceLifecycleListener(tracer, "bank.transfer");
        Map<String, Object> state = Map.of(
                GraphLifecycleListener.EXECUTION_ID_KEY, "graph-run-1",
                "_latestUserInput", CANARY,
                "transfer.receiver", CANARY);

        listener.onStart("__START__", state, runnableConfig);
        listener.before("extractParams", state, runnableConfig, 1L);
        Span atomicCall = tracer.spanBuilder("gen_ai.chat qwen-plus").startSpan();
        atomicCall.end();
        listener.after("extractParams", state, runnableConfig, 2L);
        listener.before("paramRouter", state, runnableConfig, 3L);
        listener.after("paramRouter", state, runnableConfig, 4L);
        listener.finish(state, "WAITING_USER");

        List<SpanData> spans = exporter.getFinishedSpanItems();
        SpanData run = span(spans, "agent.graph.run bank.transfer");
        SpanData extract = span(spans, "agent.graph.node extractParams");
        SpanData router = span(spans, "agent.graph.node paramRouter");
        SpanData atomic = span(spans, "gen_ai.chat qwen-plus");

        assertThat(extract.getParentSpanId()).isEqualTo(run.getSpanId());
        assertThat(router.getParentSpanId()).isEqualTo(run.getSpanId());
        assertThat(atomic.getParentSpanId()).isEqualTo(extract.getSpanId());
        assertThat(run.getAttributes().get(AttributeKey.stringKey("ai.span.kind")))
                .isEqualTo("GRAPH_RUN");
        assertThat(extract.getAttributes().get(AttributeKey.stringKey("ai.span.kind")))
                .isEqualTo("GRAPH_NODE");
        assertThat(run.getAttributes().get(AttributeKey.stringKey("graph.outcome")))
                .isEqualTo("WAITING_USER");
        assertThat(spans).extracting(SpanData::getName)
                .doesNotContain("agent.graph.node askReceiver", "agent.graph.node executeTransfer");
        assertThat(spans)
                .flatExtracting(span -> span.getAttributes().asMap().values())
                .noneMatch(value -> String.valueOf(value).contains(CANARY));
    }

    @Test
    void supportsARepeatedNodeWithoutLeakingOrOverwritingTheEarlierSpan() {
        GraphTraceLifecycleListener listener = new GraphTraceLifecycleListener(tracer, "bank.transfer");
        Map<String, Object> state = Map.of(GraphLifecycleListener.EXECUTION_ID_KEY, "graph-run-repeat");

        listener.onStart("__START__", state, runnableConfig);
        listener.before("paramRouter", state, runnableConfig, 1L);
        listener.after("paramRouter", state, runnableConfig, 2L);
        listener.before("paramRouter", state, runnableConfig, 3L);
        listener.after("paramRouter", state, runnableConfig, 4L);
        listener.finish(state, "COMPLETED");

        assertThat(exporter.getFinishedSpanItems())
                .filteredOn(span -> span.getName().equals("agent.graph.node paramRouter"))
                .hasSize(2);
    }

    private SpanData span(List<SpanData> spans, String name) {
        return spans.stream()
                .filter(span -> span.getName().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing span: " + name));
    }
}
