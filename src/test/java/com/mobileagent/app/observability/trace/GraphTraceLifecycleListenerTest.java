package com.mobileagent.app.observability.trace;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.mobileagent.app.observability.AgentSpanContext;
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

    @Test
    void orchestrationPrivateTurnAliasesKeepTheFrozenSpanDisplayLocale() {
        var frozen = new com.mobileagent.app.i18n.TurnContext.Frozen("orch-display-turn", "en-US", null);
        com.mobileagent.app.i18n.TurnContext.open("orch-display-session", frozen);
        com.mobileagent.app.i18n.TurnContext.bindCurrent(null);
        var listener = new GraphTraceLifecycleListener(tracer, "orchestration");
        Map<String, Object> state = Map.of(GraphLifecycleListener.EXECUTION_ID_KEY, "orch-display-run",
                com.mobileagent.app.orchestration.model.OrchestrationStateKeys.TURN_ID, frozen.turnId(),
                com.mobileagent.app.orchestration.model.OrchestrationStateKeys.TURN_LOCALE, frozen.locale());
        try {
            listener.before("extractParams", state, runnableConfig, 1L);
            listener.after("extractParams", state, runnableConfig, 2L);
            listener.finish(state, "COMPLETED");
            SpanData node = span(exporter.getFinishedSpanItems(), "agent.graph.node extractParams");
            assertThat(node.getAttributes().get(AttributeKey.stringKey("display.locale"))).isEqualTo("en-US");
            assertThat(node.getAttributes().get(AttributeKey.stringKey("display.name"))).isEqualTo("Parameter extraction");
        } finally {
            com.mobileagent.app.i18n.TurnContext.close("orch-display-session", frozen.turnId());
            com.mobileagent.app.i18n.TurnContext.bindCurrent(null);
        }
    }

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
        AgentSpanContext.configureGovernedContent(true);
    }

    @AfterEach
    void tearDown() {
        AgentSpanContext.clear();
        tracerProvider.close();
        exporter.close();
    }

    @Test
    void emitsRunActualNodesAndAtomicCallAsAThreeLevelTreeWithCompactNodeIo() {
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
        assertThat(extract.getAttributes().get(AttributeKey.stringKey("ai.io.prompt")))
                .contains("transfer.receiver")
                .contains(CANARY);
        assertThat(extract.getAttributes().get(AttributeKey.stringKey("graph.node.input")))
                .contains(CANARY);
        assertThat(extract.getAttributes().get(AttributeKey.stringKey("ai.io.prompt")))
                .doesNotContain("graph-run-1");
        assertThat(router.getAttributes().get(AttributeKey.stringKey("ai.io.response")))
                .isNotBlank();
    }

    @Test
    void interruptBeforeDoesNotEmitSpanForNextNode() {
        GraphTraceLifecycleListener listener = new GraphTraceLifecycleListener(tracer, "bank.transfer");
        Map<String, Object> state = new HashMap<>();
        state.put(GraphLifecycleListener.EXECUTION_ID_KEY, "graph-run-wait");
        state.put("_latestUserInput", "我想转账");
        state.put("_question", "请问您要转给谁？");

        listener.onStart("__START__", state, runnableConfig);
        listener.before("extractParams", state, runnableConfig, 1L);
        listener.after("extractParams", state, runnableConfig, 2L);
        listener.before("paramRouter", state, runnableConfig, 3L);
        listener.after("paramRouter", state, runnableConfig, 4L);
        listener.finish(state, "WAITING_USER", "askReceiver");

        List<SpanData> spans = exporter.getFinishedSpanItems();
        assertThat(spans).extracting(SpanData::getName)
                .contains("agent.graph.node extractParams", "agent.graph.node paramRouter")
                .doesNotContain("agent.graph.node askReceiver")
                .doesNotContain("agent.graph.node executeTransfer");
        SpanData run = span(spans, "agent.graph.run bank.transfer");
        assertThat(run.getAttributes().get(AttributeKey.stringKey("graph.outcome")))
                .isEqualTo("WAITING_USER");
        assertThat(spans.stream().filter(s -> s.getName().equals("agent.graph.node paramRouter")).count())
                .isEqualTo(1);
    }

    @Test
    void nodeBeforePushesCallerContextAndAfterPopsWithoutClearingEnvelope() {
        AgentSpanContext envelope = AgentSpanContext.set("L0", "DomainRouter", "TRANSFER", "sess-1", null);
        GraphTraceLifecycleListener listener = new GraphTraceLifecycleListener(tracer, "bank.transfer");
        Map<String, Object> state = Map.of(GraphLifecycleListener.EXECUTION_ID_KEY, "graph-run-ctx");

        listener.onStart("__START__", state, runnableConfig);
        listener.before("extractParams", state, runnableConfig, 1L);
        assertThat(AgentSpanContext.get().getAgentName()).isEqualTo("extractParams");
        assertThat(AgentSpanContext.get().getAgentLayer()).isEqualTo("L2");
        listener.after("extractParams", state, runnableConfig, 2L);
        listener.finish(state, "COMPLETED");

        assertThat(AgentSpanContext.get()).isSameAs(envelope);
        assertThat(AgentSpanContext.get().getAgentName()).isEqualTo("DomainRouter");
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

    @Test
    void afterWritesBusinessOutputNotJustEchoedUserInput() {
        GraphTraceLifecycleListener listener = new GraphTraceLifecycleListener(tracer, "bank.account");
        Map<String, Object> beforeState = Map.of(
                GraphLifecycleListener.EXECUTION_ID_KEY, "graph-run-balance",
                "_latestUserInput", "查一下我的账户余额");
        Map<String, Object> afterState = new HashMap<>(beforeState);
        afterState.put("_outputContent", "您的活期余额为 12,345.67 元");
        afterState.put("_summaryContent", "BILL_ACCOUNT_QUERY: ok");
        afterState.put("_outputType", "TEXT");
        afterState.put("_isFinal", true);

        listener.onStart("__START__", beforeState, runnableConfig);
        listener.before("executeBalanceQuery", beforeState, runnableConfig, 1L);
        listener.after("executeBalanceQuery", afterState, runnableConfig, 2L);
        listener.finish(afterState, "COMPLETED");

        SpanData node = span(exporter.getFinishedSpanItems(), "agent.graph.node executeBalanceQuery");
        assertThat(node.getAttributes().get(AttributeKey.stringKey("ai.io.prompt")))
                .contains("_latestUserInput")
                .contains("查一下我的账户余额")
                .doesNotContain("_outputContent");
        assertThat(node.getAttributes().get(AttributeKey.stringKey("ai.io.response")))
                .contains("_outputContent")
                .contains("您的活期余额为 12,345.67 元")
                .contains("_summaryContent");
        assertThat(node.getAttributes().get(AttributeKey.stringKey("graph.node.output")))
                .contains("12,345.67");
    }

    @Test
    void extractParamsOutputIncludesNullSlotsAndExtractResult() {
        GraphTraceLifecycleListener listener = new GraphTraceLifecycleListener(tracer, "bank.transfer");
        Map<String, Object> before = new HashMap<>();
        before.put(GraphLifecycleListener.EXECUTION_ID_KEY, "graph-run-extract");
        before.put("_latestUserInput", "我要转账");
        Map<String, Object> after = new HashMap<>(before);
        after.put("transfer.receiver", null);
        after.put("transfer.amount", null);
        after.put("transfer.purpose", null);
        Map<String, Object> extract = new LinkedHashMap<>();
        extract.put("receiver", null);
        extract.put("amount", null);
        extract.put("purpose", null);
        after.put("_extractResult", extract);

        listener.onStart("__START__", before, runnableConfig);
        listener.before("extractParams", before, runnableConfig, 1L);
        listener.after("extractParams", after, runnableConfig, 2L);
        listener.finish(after, "WAITING_USER");

        SpanData node = span(exporter.getFinishedSpanItems(), "agent.graph.node extractParams");
        String input = node.getAttributes().get(AttributeKey.stringKey("ai.io.prompt"));
        String output = node.getAttributes().get(AttributeKey.stringKey("ai.io.response"));
        assertThat(input).contains("_latestUserInput").contains("我要转账");
        assertThat(output)
                .contains("_extractResult")
                .contains("transfer.receiver")
                .contains("\"receiver\":null")
                .isNotEqualTo(input);
    }

    @Test
    void afterProjectsIoForNonTransferL2GraphsNotJustLatestUserInput() {
        GraphTraceLifecycleListener listener = new GraphTraceLifecycleListener(tracer, "WealthFilterGraph");
        Map<String, Object> before = new HashMap<>();
        before.put(GraphLifecycleListener.EXECUTION_ID_KEY, "graph-run-filter");
        before.put("_latestUserInput", "有哪些稳健型的理财产品？");
        before.put("wealthFilter_riskLevel", "稳健");
        before.put("messages", List.of("RAW_HISTORY"));
        Map<String, Object> after = new HashMap<>(before);
        after.put("_outputContent", "稳利宝稳健版: 年化3.1%");
        after.put("_summaryContent", "WEALTH_FILTER: risk=稳健");
        after.put("_paramName", "ALL_GOOD");

        listener.onStart("__START__", before, runnableConfig);
        listener.before("executeWealthFilter", before, runnableConfig, 1L);
        listener.after("executeWealthFilter", after, runnableConfig, 2L);
        listener.finish(after, "COMPLETED");

        SpanData node = span(exporter.getFinishedSpanItems(), "agent.graph.node executeWealthFilter");
        assertThat(node.getAttributes().get(AttributeKey.stringKey("ai.io.prompt")))
                .contains("wealthFilter_riskLevel")
                .contains("_latestUserInput")
                .doesNotContain("RAW_HISTORY");
        assertThat(node.getAttributes().get(AttributeKey.stringKey("ai.io.response")))
                .contains("_outputContent")
                .contains("稳利宝稳健版")
                .contains("_summaryContent")
                .contains("_paramName");
    }

    @Test
    void afterProjectsPurchaseAndRiskAndCompareKeys() {
        GraphTraceLifecycleListener listener = new GraphTraceLifecycleListener(tracer, "WealthPurchaseGraph");
        Map<String, Object> after = new HashMap<>();
        after.put(GraphLifecycleListener.EXECUTION_ID_KEY, "graph-run-purchase");
        after.put("fundPurchase.fundName", "朝朝盈");
        after.put("fundPurchase.amount", "10000");
        after.put("risk.ageRange", "45岁左右");
        after.put("compare.product1", "稳利宝");
        after.put("_outputContent", "购买已提交");
        after.put("_summaryContent", "WEALTH_PURCHASE: ok");
        after.put("streaming_output", "Flux");
        after.put("_sessionId", "hidden-session");

        listener.onStart("__START__", after, runnableConfig);
        listener.before("submitOrder", after, runnableConfig, 1L);
        listener.after("submitOrder", after, runnableConfig, 2L);
        listener.finish(after, "COMPLETED");

        SpanData node = span(exporter.getFinishedSpanItems(), "agent.graph.node submitOrder");
        String io = node.getAttributes().get(AttributeKey.stringKey("ai.io.response"));
        assertThat(io)
                .contains("fundPurchase.fundName")
                .contains("朝朝盈")
                .contains("risk.ageRange")
                .contains("compare.product1")
                .contains("_outputContent")
                .contains("_summaryContent")
                .doesNotContain("streaming_output")
                .doesNotContain("hidden-session");
    }

    @Test
    void orchControlNodeOutputIsDeltaNotEchoedSessionKeys() {
        GraphTraceLifecycleListener listener = new GraphTraceLifecycleListener(tracer, "orchestration");
        Map<String, Object> before = new LinkedHashMap<>();
        before.put(GraphLifecycleListener.EXECUTION_ID_KEY, "graph-run-orch");
        before.put("orch_sessionId", "sfd417aa5661d");
        before.put("orch_originalRequest", "先查询余额，然后再买1万的汇添富理财产品。");
        Map<String, Object> after = new LinkedHashMap<>(before);
        after.put("orch_status", "EXECUTING");
        after.put("orch_agentName", "wealth_agent");
        after.put("orch_nextAction", "conditionCheck");
        after.put("orch_stepStatus", "RUNNING");
        after.put("orch_currentStepIndex", 0);
        after.put("messages", List.of("INTERNAL_TASK"));

        listener.onStart("__START__", before, runnableConfig);
        listener.before("executeStepNode", before, runnableConfig, 1L);
        listener.after("executeStepNode", after, runnableConfig, 2L);
        listener.finish(after, "COMPLETED");

        SpanData node = span(exporter.getFinishedSpanItems(), "agent.graph.node executeStepNode");
        String input = node.getAttributes().get(AttributeKey.stringKey("ai.io.prompt"));
        String output = node.getAttributes().get(AttributeKey.stringKey("ai.io.response"));
        assertThat(input)
                .contains("orch_sessionId")
                .contains("orch_originalRequest")
                .doesNotContain("orch_agentName")
                .doesNotContain("INTERNAL_TASK");
        assertThat(output)
                .contains("executeStepNode")
                .contains("orch_agentName")
                .contains("wealth_agent")
                .contains("orch_status")
                .contains("EXECUTING")
                .doesNotContain("orch_originalRequest")
                .doesNotContain("INTERNAL_TASK")
                .isNotEqualTo(input);
        assertThat(node.getAttributes().get(AttributeKey.stringKey("graph.node.output")))
                .contains("wealth_agent");
    }

    @Test
    void wealthAgentOutputIncludesResultKeyNotJustSessionEcho() {
        GraphTraceLifecycleListener listener = new GraphTraceLifecycleListener(tracer, "orchestration");
        Map<String, Object> before = new LinkedHashMap<>();
        before.put(GraphLifecycleListener.EXECUTION_ID_KEY, "graph-run-wealth");
        before.put("orch_sessionId", "sfd417aa5661d");
        before.put("orch_originalRequest", "先查询余额，然后再买1万的汇添富理财产品。");
        before.put("orch_status", "EXECUTING");
        Map<String, Object> after = new LinkedHashMap<>(before);
        after.put("wealth_result", "已提交汇添富理财申购 10000 元");
        after.put("orch_stepStatus", "COMPLETED");

        listener.onStart("__START__", before, runnableConfig);
        listener.before("wealth_agent", before, runnableConfig, 1L);
        listener.after("wealth_agent", after, runnableConfig, 2L);
        listener.finish(after, "COMPLETED");

        SpanData node = span(exporter.getFinishedSpanItems(), "agent.graph.node wealth_agent");
        String input = node.getAttributes().get(AttributeKey.stringKey("ai.io.prompt"));
        String output = node.getAttributes().get(AttributeKey.stringKey("ai.io.response"));
        assertThat(input).contains("orch_sessionId").doesNotContain("wealth_result");
        assertThat(output)
                .contains("wealth_result")
                .contains("已提交汇添富理财申购")
                .doesNotContain("orch_originalRequest")
                .isNotEqualTo(input);
    }

    @Test
    void fallsBackToThreadIdWhenExecutionIdMissing() {
        GraphTraceLifecycleListener listener = new GraphTraceLifecycleListener(tracer, "WealthPurchaseGraph");
        Map<String, Object> state = new HashMap<>();
        state.put("_threadId", "thread-purchase-1");
        state.put("fundPurchase.fundName", "汇添富");

        listener.onStart("__START__", state, runnableConfig);
        listener.before("extractParams", state, runnableConfig, 1L);
        listener.after("extractParams", state, runnableConfig, 2L);
        listener.finish(state, "COMPLETED");

        assertThat(exporter.getFinishedSpanItems())
                .extracting(SpanData::getName)
                .contains("agent.graph.run WealthPurchaseGraph", "agent.graph.node extractParams");
    }

    private SpanData span(List<SpanData> spans, String name) {
        return spans.stream()
                .filter(span -> span.getName().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing span: " + name));
    }
}
