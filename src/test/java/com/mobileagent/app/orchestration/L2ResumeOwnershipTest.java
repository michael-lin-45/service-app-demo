package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.mobileagent.app.data.ChunkType;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.execution.CancellableNode;
import com.mobileagent.app.execution.GraphExecutionEngine;
import com.mobileagent.app.execution.TurnAbortException;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.observability.ObservabilityMetrics;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import com.mobileagent.app.orchestration.tool.L2GraphTool;
import com.mobileagent.app.orchestration.tool.OrchestrationStateAccessor;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Deterministic resume-ownership contract. Two real graphs, each with its own MemorySaver:
 * a step interrupted in graph A must never be resumed through graph B. The fixture only
 * controls which tool is called and the orchestration pending state; checkpoint,
 * updateState and resume are the real implementations.
 */
class L2ResumeOwnershipTest {

    private static final String STEP_ID = "step-1";
    private static final String TRACE_ID = "trace-1";

    @AfterEach
    void clearTurn() {
        TurnContext.bindCurrent(null);
    }

    @Test
    void foreignGraphCannotResumeAnotherGraphsCheckpoint() throws Exception {
        var saverA = new MemorySaver();
        var saverB = new MemorySaver();
        var businessA = new AtomicInteger();
        var businessB = new AtomicInteger();
        var graphA = interruptedGraph(saverA, businessA, "A result");
        var graphB = interruptedGraph(saverB, businessB, "B result");

        var registry = new SubGraphRegistry(new SubGraphProperties());
        registry.bindGraph("TOOL_A", graphA, false);
        registry.bindGraph("TOOL_B", graphB, false);
        var engine = new GraphExecutionEngine(registry, mock(ObservabilityMetrics.class), mock(MetricsRegistry.class));

        var committedPending = new LinkedHashMap<String, String>();
        var accessor = accessor(committedPending);
        var emitted = new ArrayList<StreamChunk>();
        Sinks.Many<StreamChunk> sink = Sinks.many().unicast().onBackpressureBuffer();
        sink.asFlux().subscribe(emitted::add);
        var sinks = mock(com.mobileagent.app.orchestration.StepResultSinkRegistry.class);
        when(sinks.getSink(TRACE_ID)).thenReturn(sink);

        var toolA = tool(graphA, engine, accessor, sinks, "tool_a");
        var toolB = tool(graphB, engine, accessor, sinks, "tool_b");

        var frozen = new TurnContext.Frozen("session-1", "en-US", null);
        TurnContext.open("session-1", frozen);
        TurnContext.bindCurrent(frozen);
        try {
            var extraState = new HashMap<String, Object>();
            var ctx = toolContext(extraState);

            assertThat(toolA.call("{\"input\":\"我需要办理业务\"}", ctx)).isNotBlank();
            var interrupted = committedThreadId(extraState);
            assertThat(interrupted).as("first call must record a pending L2 thread").isNotBlank();
            committedPending.put(STEP_ID, interrupted);

            assertThatThrownBy(() -> toolB.call("{\"input\":\"45\"}", ctx))
                    .isInstanceOf(TurnAbortException.class);

            assertThat(effectivePendingThreadId(extraState, committedPending))
                    .as("pending pointer must survive a foreign-graph resume attempt")
                    .isEqualTo(interrupted);
            assertThat(extraState.getOrDefault(OrchestrationStateKeys.WAITING_STEP_ID, STEP_ID))
                    .as("waiting step must remain addressable")
                    .isEqualTo(STEP_ID);
            assertThat(businessB.get()).as("the wrongly selected graph must not execute").isZero();
            assertThat(saverB.list(RunnableConfig.builder().threadId(interrupted).build()))
                    .as("the wrongly selected graph must own no checkpoint for that thread")
                    .isEmpty();
            assertThat(emitted).noneMatch(chunk -> chunk.getType() == ChunkType.COMPLETE);
        } finally {
            TurnContext.close("session-1", frozen.turnId());
        }
    }

    @Test
    void resumingTheOwningGraphStillCompletesAndClearsPending() throws Exception {
        var saverA = new MemorySaver();
        var saverB = new MemorySaver();
        var businessA = new AtomicInteger();
        var businessB = new AtomicInteger();
        var graphA = interruptedGraph(saverA, businessA, "A result");
        var graphB = interruptedGraph(saverB, businessB, "B result");

        var registry = new SubGraphRegistry(new SubGraphProperties());
        registry.bindGraph("TOOL_A", graphA, false);
        registry.bindGraph("TOOL_B", graphB, false);
        var engine = new GraphExecutionEngine(registry, mock(ObservabilityMetrics.class), mock(MetricsRegistry.class));

        var committedPending = new LinkedHashMap<String, String>();
        var accessor = accessor(committedPending);
        var emitted = new ArrayList<StreamChunk>();
        Sinks.Many<StreamChunk> sink = Sinks.many().unicast().onBackpressureBuffer();
        sink.asFlux().subscribe(emitted::add);
        var sinks = mock(com.mobileagent.app.orchestration.StepResultSinkRegistry.class);
        when(sinks.getSink(TRACE_ID)).thenReturn(sink);

        var toolA = tool(graphA, engine, accessor, sinks, "tool_a");

        var frozen = new TurnContext.Frozen("session-2", "en-US", null);
        TurnContext.open("session-2", frozen);
        TurnContext.bindCurrent(frozen);
        try {
            var extraState = new HashMap<String, Object>();
            var ctx = toolContext(extraState);

            assertThat(toolA.call("{\"input\":\"我需要办理业务\"}", ctx)).isNotBlank();
            var interrupted = committedThreadId(extraState);
            assertThat(interrupted).isNotBlank();
            committedPending.put(STEP_ID, interrupted);

            assertThat(toolA.call("{\"input\":\"45\"}", ctx)).contains("A result");
            assertThat(businessA.get()).as("owning graph resumes and executes its business node").isEqualTo(1);
            assertThat(effectivePendingThreadId(extraState, committedPending)).isNull();
        } finally {
            TurnContext.close("session-2", frozen.turnId());
        }
    }

    @Test
    void legacyPendingWithoutOwnershipBindingIsAlsoRejectedWithoutClearing() throws Exception {
        var saverA = new MemorySaver();
        var saverB = new MemorySaver();
        var businessB = new AtomicInteger();
        var graphB = interruptedGraph(saverB, businessB, "B result");
        var registry = new SubGraphRegistry(new SubGraphProperties());
        registry.bindGraph("TOOL_B", graphB, false);
        var engine = new GraphExecutionEngine(registry, mock(ObservabilityMetrics.class), mock(MetricsRegistry.class));

        var committedPending = new LinkedHashMap<String, String>();
        committedPending.put(STEP_ID, "foreign-thread-without-binding");
        var accessor = accessor(committedPending);
        var emitted = new ArrayList<StreamChunk>();
        Sinks.Many<StreamChunk> sink = Sinks.many().unicast().onBackpressureBuffer();
        sink.asFlux().subscribe(emitted::add);
        var sinks = mock(com.mobileagent.app.orchestration.StepResultSinkRegistry.class);
        when(sinks.getSink(TRACE_ID)).thenReturn(sink);
        var toolB = tool(graphB, engine, accessor, sinks, "tool_b");

        var frozen = new TurnContext.Frozen("session-3", "en-US", null);
        TurnContext.open("session-3", frozen);
        TurnContext.bindCurrent(frozen);
        try {
            var extraState = new HashMap<String, Object>();
            assertThatThrownBy(() -> toolB.call("{\"input\":\"45\"}", toolContext(extraState)))
                    .isInstanceOf(TurnAbortException.class);
            assertThat(effectivePendingThreadId(extraState, committedPending))
                    .as("legacy pending pointer must not be cleared on a failed resume")
                    .isEqualTo("foreign-thread-without-binding");
            assertThat(businessB.get()).isZero();
            assertThat(emitted).noneMatch(chunk -> chunk.getType() == ChunkType.COMPLETE);
        } finally {
            TurnContext.close("session-3", frozen.turnId());
        }
    }

    @Test
    void cancelledStepCleanupClearsMapBindingAndStepFallback() {
        var step = new com.mobileagent.app.orchestration.model.OrchestrationStep();
        step.setStepId(STEP_ID);
        step.setIndex(0);
        step.setStatus(com.mobileagent.app.orchestration.model.StepStatus.RUNNING);
        step.setCancelSignal(true);
        step.setL2ThreadId("old-thread");

        var stateMap = new LinkedHashMap<String, Object>();
        stateMap.put(OrchestrationStateKeys.STEPS, new ArrayList<>(List.of(step)));
        stateMap.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP,
                new LinkedHashMap<>(Map.of(STEP_ID, "old-thread")));
        stateMap.put(OrchestrationStateKeys.L2_STEP_RESUME_BINDING,
                new LinkedHashMap<>(Map.of(STEP_ID, "tool_a\u0001old-thread")));
        var state = new com.alibaba.cloud.ai.graph.OverAllState(stateMap);

        var updates = new HashMap<String, Object>();
        var manager = new com.mobileagent.app.orchestration.listener.StepLifecycleManager(
                mock(com.mobileagent.app.orchestration.DomainOutputKeyResolver.class),
                mock(com.mobileagent.app.memory.MemorySessionStateStoreAdapter.class),
                mock(com.mobileagent.app.orchestration.listener.StepLifecycleEventEmitter.class));
        manager.markStepCompleted(state, step, TRACE_ID, updates);

        assertThat(step.getL2ThreadId()).as("cancelled step must not keep the old thread pointer").isNull();
        @SuppressWarnings("unchecked")
        Map<String, String> threadMap = (Map<String, String>) updates.get(OrchestrationStateKeys.L2_STEP_THREAD_MAP);
        assertThat(threadMap).doesNotContainKey(STEP_ID);
        @SuppressWarnings("unchecked")
        Map<String, String> bindings = (Map<String, String>) updates.get(OrchestrationStateKeys.L2_STEP_RESUME_BINDING);
        assertThat(bindings).doesNotContainKey(STEP_ID);
    }

    @Test
    void businessSwitchCleanupClearsThreadPointerAndStepFallback() {
        var cancelled = new com.mobileagent.app.orchestration.model.OrchestrationStep();
        cancelled.setStepId("s-1");
        cancelled.setIndex(0);
        cancelled.setStatus(com.mobileagent.app.orchestration.model.StepStatus.CANCELLED);
        cancelled.setL2ThreadId("old-thread");

        var steps = new ArrayList<Object>(List.of(cancelled));
        var context = new com.mobileagent.app.orchestration.decompose.DecomposeContext(
                steps, 0, null, null,
                new LinkedHashMap<>(Map.of("s-1", "old-thread")), "取消转账");
        context.setHasImmediateAnswer(true);
        context.setAnswerContent("继续");

        var executor = new com.mobileagent.app.orchestration.decompose.DecomposeOperationExecutor(
                new SubGraphProperties(),
                mock(com.mobileagent.app.orchestration.model.StepTypeResolver.class),
                new com.mobileagent.app.orchestration.model.OrchestrationProperties(),
                List.of());
        Map<String, Object> update = executor.execute(context, new ArrayList<>());

        assertThat(cancelled.getL2ThreadId()).as("business switch must clear the step fallback pointer").isNull();
        assertThat(com.mobileagent.app.orchestration.model.StepThreadMapHelper.get(update))
                .doesNotContainKey("s-1");
    }

    // ===== fixture =====

    private CompiledGraph interruptedGraph(MemorySaver saver, AtomicInteger business, String output) throws Exception {
        KeyStrategyFactory keys = () -> {
            Map<String, KeyStrategy> values = new HashMap<>();
            for (String key : List.of("messages", "_latestUserInput", "_threadId", "_sessionId",
                    "_question", "_outputContent", "_summaryContent", "_isFinal", "_outputType",
                    "turn.id", "turn.locale", "turn.productCode")) {
                values.put(key, new ReplaceStrategy());
            }
            return values;
        };
        return new StateGraph(keys)
                .addNode("ask", CancellableNode.node_async(state -> Map.of("_question", "请提供年龄")))
                .addNode("generate", CancellableNode.node_async(state -> {
                    business.incrementAndGet();
                    return Map.of("_outputContent", output, "_summaryContent", "controlled summary",
                            "_question", "");
                }))
                .addEdge(START, "ask")
                .addEdge("ask", "generate")
                .addEdge("generate", END)
                .compile(CompileConfig.builder()
                        .saverConfig(SaverConfig.builder().register(saver).build())
                        .interruptBefore(new String[]{"generate"})
                        .build());
    }

    private OrchestrationStateAccessor accessor(Map<String, String> committedPending) {
        var accessor = mock(OrchestrationStateAccessor.class);
        when(accessor.extractTraceId(any())).thenReturn(TRACE_ID);
        when(accessor.readCurrentStepId(any())).thenReturn(Optional.of(STEP_ID));
        when(accessor.readSessionId(any())).thenReturn(Optional.of("session"));
        when(accessor.readStepIntent(any(), anyString())).thenReturn(Optional.empty());
        when(accessor.isCancelStep(any(), anyString())).thenReturn(false);
        when(accessor.readStepRewrittenInput(any(), eq(STEP_ID))).thenReturn(Optional.of("45"));
        when(accessor.readL2ThreadIdFromStep(any(), eq(STEP_ID))).thenReturn(Optional.empty());
        when(accessor.readStepThreadMap(any())).thenAnswer(invocation ->
                committedPending.isEmpty() ? Optional.empty() : Optional.of(new LinkedHashMap<>(committedPending)));
        return accessor;
    }

    private L2GraphTool tool(CompiledGraph graph, GraphExecutionEngine engine,
                             OrchestrationStateAccessor accessor,
                             com.mobileagent.app.orchestration.StepResultSinkRegistry sinks, String name) {
        var props = new OrchestrationProperties();
        props.getGlobal().setTimeoutSeconds(10);
        return new L2GraphTool(graph, engine, accessor, name, "controlled", sinks, props, mock(StepTypeResolver.class));
    }

    private ToolContext toolContext(Map<String, Object> extraState) {
        return new ToolContext(Map.of(
                "_AGENT_STATE_FOR_UPDATE_", extraState,
                "_AGENT_CONFIG_", RunnableConfig.builder().threadId(TRACE_ID).build()));
    }

    @SuppressWarnings("unchecked")
    private String committedThreadId(Map<String, Object> extraState) {
        var map = (Map<String, String>) extraState.get(OrchestrationStateKeys.L2_STEP_THREAD_MAP);
        return map == null ? null : map.get(STEP_ID);
    }

    @SuppressWarnings("unchecked")
    private String effectivePendingThreadId(Map<String, Object> extraState, Map<String, String> committed) {
        if (extraState.containsKey(OrchestrationStateKeys.L2_STEP_THREAD_MAP)) {
            var map = (Map<String, String>) extraState.get(OrchestrationStateKeys.L2_STEP_THREAD_MAP);
            return map == null ? null : map.get(STEP_ID);
        }
        return committed.get(STEP_ID);
    }
}
