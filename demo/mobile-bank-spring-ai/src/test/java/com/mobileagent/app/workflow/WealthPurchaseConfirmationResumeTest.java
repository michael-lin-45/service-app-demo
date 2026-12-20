package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.config.BankingCustomerProperties;
import com.mobileagent.app.data.ChunkType;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.execution.GraphExecutionEngine;
import com.mobileagent.app.execution.MissingCheckpointException;
import com.mobileagent.app.execution.TurnAbortException;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.observability.ObservabilityMetrics;
import com.mobileagent.app.observability.SpanNaming;
import com.mobileagent.app.observability.trace.GraphDefinitionRegistry;
import com.mobileagent.app.observability.trace.GraphTraceLifecycleListener;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.springframework.test.util.ReflectionTestUtils;
import com.mobileagent.app.orchestration.OrchestrationBusinessResultBridge;
import com.mobileagent.app.orchestration.StepResultSinkRegistry;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.StepResumeBindingHelper;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import com.mobileagent.app.orchestration.tool.L2GraphTool;
import com.mobileagent.app.orchestration.tool.OrchestrationStateAccessor;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class WealthPurchaseConfirmationResumeTest {
    private static final String INTENT = "WEALTH_PURCHASE";
    private static final String SESSION = "confirmation-resume-session";
    private static final String THREAD = SESSION + "-purchase";
    private static final String ORCHESTRATION_TRACE = SESSION + "-orchestration";
    private static final String PURCHASE_STEP = "s-0";
    private static final String PURCHASE_TOOL = "wealth_purchase";
    private static final String CUSTOMER = "fixture-customer";
    private static final String FUND = "汇添富稳健债券";
    private static final String ACCOUNT = "尾号****1234 储蓄卡";
    private static final String PREVIEW = "PV-component";
    private static final String R22_REPLY = "基金名称：" + FUND + "，购买金额：10000元，扣款账户：" + ACCOUNT;
    private static final String R25_CARD_REPLY = FUND + "，购买10000元，扣款账户尾号1234";
    private static final String R32_REWRITTEN_REPLY = FUND + "，购买 10000 元，扣款账户尾号 1234";
    private static final String PLANNER_CONFIRMATION_REWRITE = "确认购买" + FUND + "，金额10000元，扣款账户尾号1234";
    private static final String SKILL_PREVIEW = """
            基金名称: 汇添富稳健债券
            基金代码: HTF-WJ
            风险等级: R2
            购买金额: 10000.0 元
            扣款账户: 尾号****1234 储蓄卡
            净值: 1.25
            预计份额: 8000.0""";

    private final List<List<String>> scriptCalls = new ArrayList<>();
    private final List<Prompt> confirmationPrompts = new ArrayList<>();
    private final ObjectMapper mapper = new ObjectMapper();
    private final SimpleMeterRegistry skillMeters = new SimpleMeterRegistry();
    private final InMemorySpanExporter skillTraces = InMemorySpanExporter.create();
    private final Map<String, CountDownLatch> exportedL2Envelopes = new ConcurrentHashMap<>();
    private SdkTracerProvider tracerProvider;
    private RuntimeException confirmationFailure;
    private boolean captureSkillSpan = true;
    private GraphExecutionEngine engine;
    private CompiledGraph graph;
    private PurchaseGraphFactory purchaseGraphFactory;
    private SubGraphRegistry purchaseRegistry;
    private String agentQuestion;
    private String fallbackCommand;
    private String faultAt;
    private boolean duplicateLastFour;
    private Runnable submitGate = () -> {};
    private String previewDebitAccount = "account-1234";
    private int turnNumber;
    private TurnContext.Frozen turn;

    @BeforeEach
    void configure() throws Exception {
        tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(skillTraces))
                .addSpanProcessor(new SpanProcessor() {
                    @Override public boolean isStartRequired() { return false; }
                    @Override public boolean isEndRequired() { return true; }
                    @Override public void onStart(Context parent, ReadWriteSpan span) {}
                    @Override public void onEnd(ReadableSpan span) {
                        if (span.getName().equals("L2-WEALTH_PURCHASE")) {
                            exportedL2Envelopes.computeIfAbsent(span.getSpanContext().getSpanId(),
                                    absent -> new CountDownLatch(1)).countDown();
                        }
                    }
                })
                .build();
        AgentSpanContext.installTracer(tracerProvider.get("purchase-l2-test"));
        var extract = mock(ChatModel.class);
        when(extract.call(any(Prompt.class))).thenReturn(text(
                "{\"fundName\":\"" + FUND + "\",\"amount\":10000}"));
        var confirmation = mock(ChatModel.class);
        when(confirmation.stream(any(Prompt.class)))
                .thenAnswer(invocation -> confirmationFailure != null
                        ? Flux.error(confirmationFailure)
                        : Flux.just(confirmationResponse(invocation.getArgument(0))));
        var scripts = mock(ScriptExecutor.class);
        when(scripts.execute(anyString(), any(String[].class))).thenAnswer(invocation -> {
            String[] args = (String[]) invocation.getRawArguments()[1];
            scriptCalls.add(List.of(args));
            assertThat(args[2]).isEqualTo("--customer-id");
            assertThat(args[3]).isEqualTo(CUSTOMER);
            if ("submit".equals(args[1])) submitGate.run();
            return scriptResponse(args[1]);
        });
        var registry = new SubGraphRegistry(new SubGraphProperties());
        registry.register(INTENT, "purchase", "{}", true, "OPERATION", null);
        var customer = mock(BankingCustomerProperties.class);
        when(customer.getCustomerId()).thenReturn(CUSTOMER);
        purchaseGraphFactory = () -> {
            var purchase = new WealthPurchaseGraphConfig(extract, confirmation, MemorySaver::new,
                    mapper, registry, null, customer, scripts);
            ReflectionTestUtils.setField(purchase, "skillTracer",
                    captureSkillSpan ? tracerProvider.get("purchase-skill-test") : null);
            ReflectionTestUtils.setField(purchase, "skillMetrics", skillMeters);
            return purchase.wealthPurchaseGraph();
        };
        purchaseRegistry = registry;
        graph = purchaseGraphFactory.create();
        engine = new GraphExecutionEngine(registry, mock(ObservabilityMetrics.class), mock(MetricsRegistry.class));
    }

    @AfterEach
    void closeTraceProvider() {
        skillMeters.close();
        tracerProvider.close();
        AgentSpanContext.installTracer(GlobalOpenTelemetry.getTracer(SpanNaming.APP));
    }

    @AfterEach
    void closeTurn() {
        if (turn != null) {
            TurnContext.close(SESSION, turn.turnId());
        }
        TurnContext.bindCurrent(null);
        AgentSpanContext.clear();
    }

    @Test
    void recordsPurchaseSdkCallbacksDefinitionWriteAndExportAcrossCheckpointTurns() throws Exception {
        List<ReadWriteSpan> sourceStarts = new CopyOnWriteArrayList<>();
        List<SpanData> sourceEnds = new CopyOnWriteArrayList<>();
        InMemorySpanExporter outlet = InMemorySpanExporter.create();
        SpanProcessor observer = new SpanProcessor() {
            @Override public boolean isStartRequired() { return true; }
            @Override public boolean isEndRequired() { return true; }
            @Override public void onStart(Context parent, ReadWriteSpan span) { sourceStarts.add(span); }
            @Override public void onEnd(ReadableSpan span) { sourceEnds.add(span.toSpanData()); }
        };

        Tracer previous = (Tracer) ReflectionTestUtils.getField(GraphTraceLifecycleListener.class, "defaultTracer");
        boolean previousGovernedContent = AgentSpanContext.includePromptContent();
        try (SdkTracerProvider proof = SdkTracerProvider.builder()
                .addSpanProcessor(observer)
                .addSpanProcessor(SimpleSpanProcessor.create(outlet)).build()) {
            Tracer tracer = proof.get("purchase-graph-source-probe");
            GraphTraceLifecycleListener.installDefaultTracer(tracer);
            AgentSpanContext.configureGovernedContent(true);
            assertThat(AgentSpanContext.includePromptContent()).isTrue();
            graph = purchaseGraphFactory.create();
            assertThat(graph).isSameAs(purchaseRegistry.getGraph(INTENT));
            assertThat(purchaseRegistry.isStreamable(INTENT)).isFalse();
            System.out.println("PURCHASE_TRACE compiledRecursionLimit=" + graph.compileConfig.recursionLimit());
            assertThat(graph.compileConfig.interruptsBefore()).contains("askDebitAccount", "askConfirmation");
            System.out.println("PURCHASE_TRACE listeners=" + graph.compileConfig.lifecycleListeners().stream()
                    .map(listener -> listener.getClass().getName()).toList());
            String definition = GraphDefinitionRegistry.definitionJsonOf("WealthPurchaseGraph");
            assertThat(definition).contains("askDebitAccount", "askConfirmation", "submitNode");
            assertThat(mapper.readTree(definition).get("nodes").size()).isPositive();
            var callbacks = new CallbackLog();
            graph.compileConfig.lifecycleListeners().add(callbacks);

            nextTurn();
            var first = observePurchaseTurn("amount", callbacks, tracer, sourceStarts, sourceEnds, outlet,
                    () -> last(engine.executeGraph(graph, INTENT,
                            new HashMap<>(Map.of("messages", "购买汇添富稳健债券1万元")), THREAD)));
            nextTurn();
            var second = observePurchaseTurn("account", callbacks, tracer, sourceStarts, sourceEnds, outlet,
                    () -> last(engine.resumeGraph(graph, INTENT, "1", THREAD)));
            nextTurn();
            var last = observePurchaseTurn("confirm", callbacks, tracer, sourceStarts, sourceEnds, outlet,
                    () -> last(engine.resumeGraph(graph, INTENT, R25_CARD_REPLY, THREAD)));

            assertThat(List.of(first.traceId(), second.traceId(), last.traceId())).doesNotHaveDuplicates();
            assertThat(List.of(first.executionId(), second.executionId(), last.executionId())).doesNotHaveDuplicates();
            assertThat(first.executionId()).isEqualTo(first.checkpointExecutionId());
            assertThat(second.executionId()).isEqualTo(second.checkpointExecutionId());
            assertThat(first.chunk().getType()).isEqualTo(ChunkType.INTERRUPTED);
            assertThat(first.next()).isEqualTo("askDebitAccount");
            assertThat(first.callbacks()).anyMatch(callback -> callback.phase().equals("start"));
            assertThat(first.callbacks()).noneMatch(callback -> callback.node().equals("askDebitAccount"));
            assertThat(second.chunk().getType()).isEqualTo(ChunkType.INTERRUPTED);
            assertThat(second.next()).isEqualTo("askConfirmation");
            assertThat(second.callbacks()).anyMatch(callback -> callback.phase().equals("before")
                    && callback.node().equals("askDebitAccount"));
            assertThat(second.callbacks()).noneMatch(callback -> callback.node().equals("askConfirmation"));
            assertThat(last.chunk().getType()).isEqualTo(ChunkType.COMPLETE);
            assertThat(last.chunk().getBusinessResultCode()).isEqualTo("ACCEPTED");
            assertThat(last.callbacks()).anyMatch(callback -> callback.phase().equals("complete"));
            assertThat(scriptCalls.stream().filter(call -> call.get(1).equals("submit"))).hasSize(1);

            assertPurchaseSourceAndOutlet(first, definition, "WAITING_USER");
            assertPurchaseSourceAndOutlet(second, definition, "WAITING_USER");
            assertPurchaseSourceAndOutlet(last, definition, "COMPLETED");

            assertThat(callbacks.sensitiveStateKeys).containsExactlyInAnyOrderElementsOf(CallbackLog.SENSITIVE_STATE_KEYS);
            System.out.println("PURCHASE_TRACE privacyNegativeControls=PASS governedEnabled=true callbacksContain="
                    + callbacks.sensitiveStateKeys.stream().sorted().toList());
        } finally {
            AgentSpanContext.configureGovernedContent(previousGovernedContent);
            ReflectionTestUtils.setField(GraphTraceLifecycleListener.class, "defaultTracer", previous);
        }
    }

    private TurnProbe observePurchaseTurn(String name, CallbackLog callbacks, Tracer tracer,
                                          List<ReadWriteSpan> starts, List<SpanData> ends,
                                          InMemorySpanExporter outlet, Supplier<StreamChunk> action) {
        int callbackOffset = callbacks.events.size();
        int startOffset = starts.size();
        int endOffset = ends.size();
        int exportOffset = outlet.getFinishedSpanItems().size();
        Span root = tracer.spanBuilder("controlled-ingress-" + name).setNoParent().startSpan();
        StreamChunk chunk;
        try (var scope = root.makeCurrent()) {
            chunk = action.get();
        } finally {
            root.end();
        }
        var checkpoint = graph.stateOf(RunnableConfig.builder().threadId(THREAD).build()).orElse(null);
        String next = checkpoint == null ? null : checkpoint.next();
        Object checkpointId = checkpoint == null ? null : checkpoint.state().data().get(GraphLifecycleListener.EXECUTION_ID_KEY);
        Object checkpointThread = checkpoint == null ? null : checkpoint.state().data().get("_threadId");
        var events = List.copyOf(callbacks.events.subList(callbackOffset, callbacks.events.size()));
        var started = starts.subList(startOffset, starts.size()).stream().map(ReadWriteSpan::toSpanData).toList();
        var ended = List.copyOf(ends.subList(endOffset, ends.size()));
        var exported = outlet.getFinishedSpanItems().subList(exportOffset, outlet.getFinishedSpanItems().size());
        System.out.println("PURCHASE_TRACE " + name + " traceId=" + root.getSpanContext().getTraceId()
                + " next=" + next + " checkpointExecutionId=" + checkpointId + " checkpointThread=" + checkpointThread
                + " callbacks=" + events);
        printEvidence(name, "started", started);
        printEvidence(name, "ended", ended);
        printEvidence(name, "exported", exported);
        return new TurnProbe(name, chunk, next, events, root.getSpanContext().getTraceId(),
                checkpointId, started, ended, exported);
    }

    private static void assertPurchaseSourceAndOutlet(TurnProbe turn, String definition, String outcome) {
        String runName = "agent.graph.run WealthPurchaseGraph";
        var sourceRuns = turn.started().stream().filter(s -> s.getName().equals(runName)).toList();
        assertThat(sourceRuns).as("%s SDK callbacks must start exactly one true purchase run", turn.name()).hasSize(1);
        SpanData source = sourceRuns.get(0);
        assertThat(source.getTraceId()).isEqualTo(turn.traceId());
        assertThat(source.getAttributes().get(AttributeKey.stringKey("graph.definition"))).isEqualTo(definition);
        var callbackIds = turn.callbacks().stream().map(Callback::executionId).distinct().toList();
        assertThat(callbackIds).hasSize(1).doesNotContainNull();
        assertThat(source.getAttributes().get(AttributeKey.stringKey("graph.run.id"))).isEqualTo(callbackIds.get(0));
        var sourceEnd = turn.ended().stream().filter(s -> s.getName().equals(runName)).toList();
        assertThat(sourceEnd).as("%s source must end within its own execution turn", turn.name()).hasSize(1);
        assertThat(sourceEnd.get(0).getSpanId()).isEqualTo(source.getSpanId());
        assertThat(sourceEnd.get(0).getAttributes().get(AttributeKey.stringKey("graph.outcome"))).isEqualTo(outcome);
        var exports = turn.exported().stream().filter(s -> s.getName().equals(runName)).toList();
        assertThat(exports).as("%s graph run reached the local exporter", turn.name()).hasSize(1);
        assertThat(exports.get(0).getSpanId()).isEqualTo(source.getSpanId());
        assertThat(exports.get(0).getAttributes().get(AttributeKey.stringKey("graph.definition"))).isEqualTo(definition);
        for (List<SpanData> stage : List.of(turn.started(), turn.ended(), turn.exported())) {
            assertThat(stage.stream().filter(span -> span.getName().startsWith("agent.graph.")).toList())
                    .allSatisfy(WealthPurchaseConfirmationResumeTest::assertPurchaseGraphContainsOnlyTraceEvidence);
        }
        var executedNodes = turn.callbacks().stream().filter(c -> c.phase().equals("before")).map(Callback::node).toList();
        assertThat(turn.exported().stream().filter(s -> s.getName().startsWith("agent.graph.node ")).toList())
                .allSatisfy(node -> {
                    assertThat(node.getTraceId()).isEqualTo(turn.traceId());
                    assertThat(node.getParentSpanId()).isEqualTo(source.getSpanId());
                }).extracting(s -> s.getAttributes().get(AttributeKey.stringKey("graph.node.id")))
                .containsExactlyInAnyOrderElementsOf(executedNodes);
    }

    private static void assertPurchaseGraphContainsOnlyTraceEvidence(SpanData span) {
        assertThat(span.getAttributes().asMap()).doesNotContainKeys(
                AttributeKey.stringKey("ai.io.prompt"), AttributeKey.stringKey("ai.io.response"),
                AttributeKey.stringKey("graph.node.input"), AttributeKey.stringKey("graph.node.output"));
        assertThat(span.getAttributes().asMap().entrySet()).allSatisfy(entry -> {
            assertThat(entry.getKey().getKey()).isIn("ai.span.kind", "graph.id", "graph.run.id",
                    "graph.node.id", "graph.start.node", "graph.definition", "graph.thread.id.token",
                    "graph.node.outcome", "graph.outcome", "graph.error.type", "display.locale", "display.name");
            assertThat(String.valueOf(entry.getValue())).doesNotContain(
                    PREVIEW, "account-1234", "account-other", "AUTH-component", "CFM-component",
                    "ORD-component", CUSTOMER, ACCOUNT, R25_CARD_REPLY, "购买汇添富稳健债券1万元");
        });
    }

    private static void printEvidence(String turn, String stage, List<SpanData> spans) {
        var evidence = spans.stream().filter(s -> s.getName().startsWith("agent.graph.") || s.getName().contains("ingress"))
                .map(s -> String.format("%s@%s:%s>%s{id=%s,def=%s,outcome=%s}", s.getName(), s.getTraceId(),
                        s.getSpanId(), s.getParentSpanId(), s.getAttributes().get(AttributeKey.stringKey("graph.run.id")),
                        s.getAttributes().get(AttributeKey.stringKey("graph.definition")) != null,
                        s.getAttributes().get(AttributeKey.stringKey("graph.outcome")))).toList();
        System.out.println("PURCHASE_TRACE " + turn + " " + stage + "=" + evidence);
    }

    @FunctionalInterface
    private interface PurchaseGraphFactory { CompiledGraph create() throws Exception; }

    private record TurnProbe(String name, StreamChunk chunk, String next, List<Callback> callbacks, String traceId,
                             Object checkpointExecutionId,
                             List<SpanData> started, List<SpanData> ended, List<SpanData> exported) {
        Object executionId() { return callbacks.get(0).executionId(); }
    }

    private record Callback(String phase, String node, Object executionId, Object stateThread, String configThread) {}

    private static final class CallbackLog implements GraphLifecycleListener {
        private static final Set<String> SENSITIVE_STATE_KEYS = Set.of(
                "_latestUserInput", "fundPurchase.customerId", "fundPurchase.accountId",
                "fundPurchase.debitAccount", "fundPurchase.availableAccounts", "fundPurchase.previewRef",
                "fundPurchase.authId", "fundPurchase.orderId");
        private final List<Callback> events = new CopyOnWriteArrayList<>();
        private final Set<String> sensitiveStateKeys = ConcurrentHashMap.newKeySet();
        @Override public void onStart(String node, Map<String, Object> state, RunnableConfig config) {
            add("start", node, state, config);
        }
        @Override public void before(String node, Map<String, Object> state, RunnableConfig config, Long timestamp) {
            add("before", node, state, config);
        }
        @Override public void after(String node, Map<String, Object> state, RunnableConfig config, Long timestamp) {
            add("after", node, state, config);
        }
        @Override public void onComplete(String node, Map<String, Object> state, RunnableConfig config) {
            add("complete", node, state, config);
        }
        @Override public void onError(String node, Map<String, Object> state, Throwable error, RunnableConfig config) {
            add("error", node, state, config);
        }
        private void add(String phase, String node, Map<String, Object> state, RunnableConfig config) {
            SENSITIVE_STATE_KEYS.stream().filter(key -> state.get(key) != null).forEach(sensitiveStateKeys::add);
            events.add(new Callback(phase, node, state.get(EXECUTION_ID_KEY), state.get("_threadId"),
                    config.threadId().orElse(null)));
        }
    }



    @Test
    void actualConfirmationSkillEmitsOneScopedSpanAndExactReplyDoesNotEmitAnother() {
        openPreview();

        SpanData skill = assertSkillSpan(StatusCode.OK);
        assertThat(skill.getAttributes().get(AttributeKey.stringKey("ai.span.kind"))).isEqualTo("SKILL");
        assertThat(skill.getAttributes().get(AttributeKey.stringKey("skill.name"))).isEqualTo("fund_purchase_confirmation");

        assertThat(resume(R25_CARD_REPLY).getBusinessResultCode()).isEqualTo("ACCEPTED");
        assertThat(confirmationPrompts).hasSize(1);
        assertSkillSpan(StatusCode.OK);
        assertThat(executions("success")).isEqualTo(1.0);
        assertThat(executions("error")).isZero();
        assertThat(skillMeters.get("ai.skill.execution.duration").tag("skill_name", "fund_purchase_confirmation")
                .timer().count()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void confirmationModelFailureEmitsExactlyOneErrorWithOrWithoutASkillSpan(boolean capture) throws Exception {
        captureSkillSpan = capture;
        graph = purchaseGraphFactory.create();
        openAccountSelection();
        assertThat(executions("error")).isZero();

        confirmationFailure = new IllegalStateException("test confirmation provider failure");
        assertThat(resume("1").getType()).isEqualTo(ChunkType.ERROR);
        if (capture) {
            assertSkillSpan(StatusCode.ERROR);
        } else {
            assertThat(skillTraces.getFinishedSpanItems()).noneMatch(span -> span.getName().startsWith("skill:"));
        }
        assertThat(skillMeters.get("ai.skill.execution.started.total").tag("skill_name", "fund_purchase_confirmation")
                .counter().count()).isEqualTo(1.0);
        assertThat(executions("error")).isEqualTo(1.0);
        assertThat(executions("success")).isZero();
        assertThat(skillMeters.find("ai.skill.execution.duration").timer()).isNull();
        assertThat(actions()).doesNotContain("submit");
    }

    @Test
    void cancellationFromAnEnteredSkillDoesNotEmitAFailure() {
        openAccountSelection();
        confirmationFailure = new CancellationException("controlled user cancellation");
        assertThatThrownBy(() -> resume("1")).isInstanceOf(CancellationException.class);
        assertSkillSpan(StatusCode.UNSET);
        assertThat(executions("error")).isZero();
        assertThat(executions("success")).isZero();
    }

    private double executions(String outcome) {
        var counter = skillMeters.find("ai.skill.execution.total")
                .tags("skill_name", "fund_purchase_confirmation", "outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    private SpanData assertSkillSpan(StatusCode result) {
        var spans = skillTraces.getFinishedSpanItems();
        var skills = spans.stream()
                .filter(span -> span.getName().equals("skill:fund_purchase_confirmation"))
                .toList();
        assertThat(skills).as("exported spans %s", spans.stream().map(SpanData::getName).toList()).hasSize(1);
        SpanData skill = skills.get(0);
        assertThat(skill.getStatus().getStatusCode()).isEqualTo(result);
        // The Reactor subscriber can receive its terminal chunk before the L2 envelope's doFinally.
        awaitGate(exportedL2Envelopes.computeIfAbsent(skill.getParentSpanId(), absent -> new CountDownLatch(1)));
        assertThat(skillTraces.getFinishedSpanItems()).anySatisfy(parent -> {
            assertThat(parent.getName()).isEqualTo("L2-WEALTH_PURCHASE");
            assertThat(parent.getTraceId()).isEqualTo(skill.getTraceId());
            assertThat(parent.getSpanId()).isEqualTo(skill.getParentSpanId());
        });
        return skill;
    }

    @ParameterizedTest
    @ValueSource(strings = {
            R22_REPLY, R25_CARD_REPLY, FUND + "，购买10000.00元，扣款账户尾号1234",
            R32_REWRITTEN_REPLY, FUND + "，购买\t10000\u00a0元，扣款账户尾号\u30001234"
    })
    void exactTypedOrSharedCardReplyResumesTheOriginalPreviewWithoutAnotherModelCall(String reply) {
        openPreview();

        var result = resume(reply);

        assertThat(confirmationPrompts).hasSize(1);
        assertThat(actions()).containsExactly("verify_confirm", "perform_auth",
                "get_sale_facts", "submit", "get_order_status");
        assertThat(scriptCalls.get(3)).containsSubsequence("--confirmation-id", PREVIEW, "--auth-id",
                "AUTH-component", "--account-id", "account-1234", "--idempotency-key", PREVIEW);
        assertThat(result.getType()).isEqualTo(ChunkType.COMPLETE);
        assertThat(result.getBusinessResultCode()).isEqualTo("ACCEPTED");
        assertThat(result.getContent()).contains("ORD-component");
    }

    @Test
    void numberedAgentQuestionCannotDisplaceTheBoundSkillPreview() {
        agentQuestion = """
                请核对以下基金购买信息：

                **购买预览：**
                - 基金名称：汇添富稳健债券
                - 购买金额：1000.0 元
                - 扣款账户：尾号****5678 理财户

                请复述：
                1. 基金名称
                2. 购买金额
                3. 扣款账户
                """;

        assertThat(openPreview().getQuestion()).isEqualTo(
                "请确认以下购买信息：\n" + SKILL_PREVIEW + "\n请复述基金名称、购买金额和扣款账户尾号。");
        assertThat(resume(R32_REWRITTEN_REPLY).getBusinessResultCode()).isEqualTo("ACCEPTED");
        assertThatThrownBy(() -> resume(R32_REWRITTEN_REPLY)).isInstanceOf(MissingCheckpointException.class);
        assertThat(actions()).containsExactly("verify_confirm", "perform_auth", "get_sale_facts",
                "submit", "get_order_status");
        assertThat(confirmationPrompts).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "其他基金，购买10000元，扣款账户尾号1234",
            FUND + "，购买1000元，扣款账户尾号1234",
            FUND + "，购买10000元，扣款账户尾号5678",
            FUND + "，购买10000元，扣款账户尾号9999",
            FUND + "，购买10000元，扣款账户尾号123",
            FUND + "，购买10000元，扣款账户尾号01234",
            FUND + "，购买10000元，扣款账户尾号1234或5678",
            FUND + "，购买10000元，扣款账户尾号1234，再帮我查账单",
            "其他基金，购买 10000 元，扣款账户尾号 1234",
            FUND + "，购买 1000 元，扣款账户尾号 1234",
            FUND + "，购买 10000 元，扣款账户尾号 5678",
            FUND + "，购买 10 000 元，扣款账户尾号 1234",
            FUND + "，购买 10000 元，扣款账户尾号 12 34",
            FUND + "，购买\n10000 元，扣款账户尾号 1234",
            FUND + "，购买 10000 元，扣款账户尾号 1234 或 5678",
            R32_REWRITTEN_REPLY + "，再帮我查账单",
            FUND + "，购买 10000 元，再帮我查账单，扣款账户尾号 1234",
            "不买" + R25_CARD_REPLY,
            FUND + "，购买",
            FUND + "，购买10000元",
            FUND + "，扣款账户尾号1234",
            "购买10000元，扣款账户尾号1234",
            FUND,
            "扣款账户",
            "购买10000元",
            "扣款账户尾号1234"
    })
    void invalidOrPartialSharedCardReplyCannotRequestVerification(String reply) {
        openPreview();

        assertThat(resume(reply).getType()).isEqualTo(ChunkType.INTERRUPTED);
        assertThat(actions()).isEmpty();
        assertThat(confirmationPrompts).hasSize(1);
        assertThat(checkpointValue("fundPurchase.previewRef")).isEqualTo(PREVIEW);
    }

    @ParameterizedTest
    @ValueSource(strings = {R25_CARD_REPLY, R32_REWRITTEN_REPLY})
    void sharedCardCannotConfirmTwoOwnedAccountsWithTheSameLastFour(String reply) {
        duplicateLastFour = true;
        openPreview();

        assertThat(resume(reply).getType()).isEqualTo(ChunkType.INTERRUPTED);
        assertThat(actions()).isEmpty();
        assertThat(confirmationPrompts).hasSize(1);
    }

    @Test
    void rewrittenSharedCardCannotConfirmAPreviewBoundToADifferentDebitAccount() {
        previewDebitAccount = "account-other";
        agentQuestion = "请确认以下购买信息：\n" + SKILL_PREVIEW;
        assertThat(openPreview().getQuestion()).isEqualTo("交易组装失败，请稍后重试。");

        var result = resume(R32_REWRITTEN_REPLY);
        assertThat(result.getType()).isEqualTo(ChunkType.INTERRUPTED);
        assertThat(result.getQuestion()).isEqualTo("交易组装失败，请稍后重试。");
        assertThat(actions()).isEmpty();
        assertThat(confirmationPrompts).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"购买金额：1000元", "扣款账户：尾号****5678 储蓄卡", "基金名称：其他产品",
            "基金名称：汇添富稳健债券，购买金额：10000元", "确认", "好的",
            "基金名称：汇添富稳健债券，购买金额：10000元，扣款账户：尾号****1234 储蓄卡，再帮我查账单"})
    void weakOrMismatchedStructuredReplyKeepsTheGraphAtConfirmation(String mismatch) {
        openPreview();
        String reply = switch (mismatch) {
            case "购买金额：1000元" -> R22_REPLY.replace("购买金额：10000元", mismatch);
            case "扣款账户：尾号****5678 储蓄卡" -> R22_REPLY.replace("扣款账户：" + ACCOUNT, mismatch);
            case "基金名称：其他产品" -> R22_REPLY.replace("基金名称：" + FUND, mismatch);
            default -> mismatch;
        };

        assertThat(resume(reply).getType()).isEqualTo(ChunkType.INTERRUPTED);
        assertThat(actions()).isEmpty();
        assertThat(confirmationPrompts).hasSize(1);
        assertThat(checkpointValue("fundPurchase.previewRef")).isEqualTo(PREVIEW);
    }

    @Test
    void explicitRefusalTerminatesWithoutVerifyingOrSubmitting() {
        openPreview();

        var result = resume("不买了");

        assertThat(result.getContent()).contains("取消");
        assertThat(actions()).isEmpty();
        assertThat(confirmationPrompts).hasSize(1);
        assertThat(executions("success")).isEqualTo(1.0);
        assertThat(executions("error")).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"execute", "submit", "resolve_fund", "create_preview"})
    void confirmationAgentCannotRunOtherPurchaseActions(String action) {
        fallbackCommand = command(action);
        openPreview();

        assertThat(resume("用储蓄卡1234买一万元汇添富稳健债券").getType()).isEqualTo(ChunkType.INTERRUPTED);
        assertThat(actions()).isEmpty();
        assertThat(confirmationPrompts).hasSize(2);
        assertThat(checkpointValue("fundPurchase.previewRef")).isEqualTo(PREVIEW);
    }

    @Test
    void naturalLanguageConfirmationStillUsesTheOriginalBoundCustomer() {
        fallbackCommand = command("verify_confirm");
        openPreview();

        var result = resume("用储蓄卡1234买一万元汇添富稳健债券");

        assertThat(confirmationPrompts).hasSize(2);
        String context = confirmationPrompts.get(1).getContents();
        assertThat(context).contains(PREVIEW, FUND, ACCOUNT, "一万元");
        assertThat(actions()).containsExactly("verify_confirm", "perform_auth",
                "get_sale_facts", "submit", "get_order_status");
        assertThat(result.getBusinessResultCode()).isEqualTo("ACCEPTED");
    }

    @Test
    void verificationTimeoutReasksWithoutStartingAuthorization() {
        openPreview();
        faultAt = "verify_confirm";

        assertThat(resume(R22_REPLY).getType()).isEqualTo(ChunkType.INTERRUPTED);
        assertThat(actions()).containsExactly("verify_confirm");
        assertThat(checkpointValue("fundPurchase.previewRef")).isEqualTo(PREVIEW);
    }

    @Test
    void unknownSubmitOutcomeDoesNotCreateAReceiptOrTriggerAnotherSubmit() {
        openPreview();
        faultAt = "submit";

        var result = resume(R22_REPLY);

        assertThat(actions()).containsExactly("verify_confirm", "perform_auth", "get_sale_facts", "submit");
        assertThat(result.getBusinessResultCode()).isNull();
        assertThat(result.getContent()).contains("确认订单状态").doesNotContain("ORD-component");
        assertThatThrownBy(() -> resume(R22_REPLY)).isInstanceOf(MissingCheckpointException.class);
        assertThat(actions()).containsExactly("verify_confirm", "perform_auth", "get_sale_facts", "submit");
    }

    @Test
    void orchestrationUsesTheCurrentCardReplyAndReusesTheAcceptedOutcomeAfterCheckpointConsumption() {
        openPreview();
        nextTurn();
        var sinks = new StepResultSinkRegistry();
        var emitted = new ArrayList<StreamChunk>();
        sinks.register(ORCHESTRATION_TRACE).asFlux().subscribe(emitted::add);
        var purchase = orchestrationPurchase(sinks);
        var first = purchase.call(PURCHASE_STEP, SESSION, THREAD, PURCHASE_TOOL);
        var repeat = purchase.call(PURCHASE_STEP, SESSION, THREAD, PURCHASE_TOOL);
        var cleared = purchase.call(PURCHASE_STEP, SESSION, null, PURCHASE_TOOL);

        String original = purchase.tool().call(PLANNER_CONFIRMATION_REWRITE, first.context());
        assertThat(original).contains("ORD-component");
        assertThat(graph.compileConfig.checkpointSaver().orElseThrow()
                .get(RunnableConfig.builder().threadId(THREAD).build())).isEmpty();
        assertThat(purchase.tool().call(PLANNER_CONFIRMATION_REWRITE, repeat.context())).isEqualTo(original);
        assertThat(purchase.tool().call(PLANNER_CONFIRMATION_REWRITE, cleared.context())).isEqualTo(original);
        assertThat(repeat.updates()).isEqualTo(first.updates());
        assertThat(cleared.updates()).isEqualTo(first.updates());
        assertAcceptedStep(repeat, original);
        assertSinglePurchase(purchase);
        assertThat(emitted).filteredOn(chunk -> chunk.getType() == ChunkType.CHUNK &&
                chunk.getContent().contains("ORD-component")).hasSize(1);
        assertThat(emitted).noneMatch(chunk -> chunk.getType() == ChunkType.ERROR);
        assertThat(confirmationPrompts).hasSize(1);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "其他基金，购买10000元，扣款账户尾号1234",
            FUND + "，购买1000元，扣款账户尾号1234",
            FUND + "，购买10000元，扣款账户尾号5678",
            "确认"
    })
    void validPlannerCardCannotReplaceMissingOrNonConfirmingCurrentTurnInput(String rawInput) {
        openPreview();
        nextTurn();
        var sinks = new StepResultSinkRegistry();
        sinks.register(ORCHESTRATION_TRACE);
        var purchase = orchestrationPurchase(sinks);
        var call = purchase.call(PURCHASE_STEP, SESSION, THREAD, PURCHASE_TOOL,
                R25_CARD_REPLY, rawInput, turn.turnId());

        assertPurchaseStillWaiting(purchase, call);
        assertThat(confirmationPrompts).hasSize(1);
    }

    @Test
    void orchestratedConfirmationKeepsOrdinaryTextAwayFromModelApproval() {
        fallbackCommand = command("verify_confirm");
        openPreview();
        nextTurn();
        var sinks = new StepResultSinkRegistry();
        sinks.register(ORCHESTRATION_TRACE);
        var purchase = orchestrationPurchase(sinks);
        var call = purchase.call(PURCHASE_STEP, SESSION, THREAD, PURCHASE_TOOL,
                R25_CARD_REPLY, "现在几点", turn.turnId());

        assertPurchaseStillWaiting(purchase, call);
        assertThat(confirmationPrompts).hasSize(1);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"previous-turn"})
    void validPlannerCardCannotAuthorizeWhenTheRawCardIsNotBoundToTheCurrentTurn(String stateTurnId) {
        openPreview();
        nextTurn();
        var sinks = new StepResultSinkRegistry();
        sinks.register(ORCHESTRATION_TRACE);
        var purchase = orchestrationPurchase(sinks);
        var call = purchase.call(PURCHASE_STEP, SESSION, THREAD, PURCHASE_TOOL,
                R25_CARD_REPLY, R25_CARD_REPLY, stateTurnId);

        assertPurchaseStillWaiting(purchase, call);
        assertThat(confirmationPrompts).hasSize(1);
        verify(purchase.engine()).resumePurchaseGraph(graph, INTENT, R25_CARD_REPLY, THREAD, Optional.empty());
    }

    @Test
    void orchestrationAccountSelectionStillUsesThePlannerAnswer() {
        openAccountSelection();
        nextTurn();
        var sinks = new StepResultSinkRegistry();
        sinks.register(ORCHESTRATION_TRACE);
        var purchase = orchestrationPurchase(sinks);
        var call = purchase.call(PURCHASE_STEP, SESSION, THREAD, PURCHASE_TOOL, "1", "2", turn.turnId());

        assertThat(purchase.tool().call("2", call.context())).contains(SKILL_PREVIEW);
        assertThat(call.updates()).containsEntry(OrchestrationStateKeys.ORCH_STATUS, "WAITING_USER");
        assertThat(checkpointValue("fundPurchase.accountId")).isEqualTo("account-1234");
        assertThat(actions()).containsExactly("get_prerequisites", "resolve_fund", "eligibility_batch",
                "list_accounts", "assembly_build");
    }

    @Test
    void concurrentOrchestrationCallsJoinTheInFlightPurchaseResume() throws Exception {
        openPreview();
        nextTurn();
        var beganSubmit = new CountDownLatch(1);
        var releaseSubmit = new CountDownLatch(1);
        var purchaseClaims = new CountDownLatch(2);
        submitGate = () -> {
            beganSubmit.countDown();
            awaitGate(releaseSubmit);
        };
        var sinks = spy(new StepResultSinkRegistry());
        sinks.register(ORCHESTRATION_TRACE);
        doAnswer(invocation -> {
            Object resume = invocation.callRealMethod();
            purchaseClaims.countDown();
            return resume;
        }).when(sinks).purchaseResume(eq(ORCHESTRATION_TRACE), eq(turn), eq(SESSION),
                eq(PURCHASE_STEP), eq(THREAD), any());
        var purchase = orchestrationPurchase(sinks);
        var first = purchase.call(PURCHASE_STEP, SESSION, THREAD, PURCHASE_TOOL);
        var repeat = purchase.call(PURCHASE_STEP, SESSION, THREAD, PURCHASE_TOOL);

        var workers = Executors.newFixedThreadPool(2);
        try {
            var firstResult = workers.submit(() -> invoke(purchase, first));
            awaitGate(beganSubmit);
            var repeatResult = workers.submit(() -> invoke(purchase, repeat));
            awaitGate(purchaseClaims);
            releaseSubmit.countDown();
            String original = firstResult.get(10, TimeUnit.SECONDS);
            assertThat(repeatResult.get(10, TimeUnit.SECONDS)).isEqualTo(original);
            assertAcceptedStep(first, original);
            assertAcceptedStep(repeat, original);
            assertSinglePurchase(purchase);
        } finally {
            releaseSubmit.countDown();
            workers.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"step", "session", "turn", "owner", "checkpoint", "registration"})
    void scopedOutcomeDoesNotOverrideAnotherExecutionIdentity(String boundary) {
        openPreview();
        nextTurn();
        var sinks = new StepResultSinkRegistry();
        sinks.register(ORCHESTRATION_TRACE);
        var purchase = orchestrationPurchase(sinks);
        var first = purchase.call(PURCHASE_STEP, SESSION, THREAD, PURCHASE_TOOL);
        assertThat(purchase.tool().call(PLANNER_CONFIRMATION_REWRITE, first.context())).contains("ORD-component");

        if ("turn".equals(boundary)) nextTurn();
        if ("registration".equals(boundary)) {
            sinks.unregister(ORCHESTRATION_TRACE);
            sinks.register(ORCHESTRATION_TRACE);
        }
        var foreign = purchase.call("step".equals(boundary) ? "s-1" : PURCHASE_STEP,
                "session".equals(boundary) ? "other-session" : SESSION,
                "checkpoint".equals(boundary) ? "foreign-checkpoint" : THREAD,
                "owner".equals(boundary) ? "wealth_transfer" : PURCHASE_TOOL);
        assertThatThrownBy(() -> purchase.tool().call(PLANNER_CONFIRMATION_REWRITE, foreign.context()))
                .isInstanceOf(TurnAbortException.class);
        assertThat(foreign.updates()).doesNotContainKeys(OrchestrationStateKeys.LAST_BUSINESS_RESULT_CODE,
                OrchestrationStateKeys.STEP_DISPLAY_CONTENT);
        assertThat(actions()).containsExactly("verify_confirm", "perform_auth", "get_sale_facts",
                "submit", "get_order_status");
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "foreign-owner"})
    void firstOrchestrationResumeStillRejectsMissingOrForeignCheckpoint(String failure) {
        openPreview();
        nextTurn();
        var sinks = new StepResultSinkRegistry();
        sinks.register(ORCHESTRATION_TRACE);
        var purchase = orchestrationPurchase(sinks);
        var invalid = purchase.call(PURCHASE_STEP, SESSION,
                "missing".equals(failure) ? "missing-checkpoint" : THREAD,
                "foreign-owner".equals(failure) ? "wealth_transfer" : PURCHASE_TOOL);
        assertThatThrownBy(() -> purchase.tool().call(PLANNER_CONFIRMATION_REWRITE, invalid.context()))
                .isInstanceOf(TurnAbortException.class);
        assertThat(invalid.updates()).isEmpty();
        assertThat(actions()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"确认", "不买了", R32_REWRITTEN_REPLY})
    void repeatedUnacceptedOutcomeKeepsTheOriginalBusinessStatus(String reply) {
        openPreview();
        nextTurn();
        faultAt = "submit";
        var sinks = new StepResultSinkRegistry();
        sinks.register(ORCHESTRATION_TRACE);
        var purchase = orchestrationPurchase(sinks);
        var first = purchase.call(PURCHASE_STEP, SESSION, THREAD, PURCHASE_TOOL,
                PLANNER_CONFIRMATION_REWRITE, reply, turn.turnId());
        var repeat = purchase.call(PURCHASE_STEP, SESSION, THREAD, PURCHASE_TOOL,
                PLANNER_CONFIRMATION_REWRITE, reply, turn.turnId());

        String original = purchase.tool().call(PLANNER_CONFIRMATION_REWRITE, first.context());
        assertThat(purchase.tool().call(PLANNER_CONFIRMATION_REWRITE, repeat.context())).isEqualTo(original);
        assertThat(repeat.updates()).isEqualTo(first.updates())
                .doesNotContainKey(OrchestrationStateKeys.LAST_BUSINESS_RESULT_CODE);
        if ("确认".equals(reply)) {
            assertThat(repeat.updates()).containsEntry(OrchestrationStateKeys.ORCH_STATUS, "WAITING_USER");
            assertThat(actions()).isEmpty();
        } else if ("不买了".equals(reply)) {
            assertThat(original).contains("取消");
            assertThat(actions()).isEmpty();
        } else {
            assertThat(original).contains("确认订单状态").doesNotContain("ORD-component");
            assertThat(actions()).containsExactly("verify_confirm", "perform_auth", "get_sale_facts", "submit");
        }
        verify(purchase.engine()).resumePurchaseGraph(graph, INTENT, PLANNER_CONFIRMATION_REWRITE, THREAD,
                Optional.of(reply));
    }

    private PurchaseTool orchestrationPurchase(StepResultSinkRegistry sinks) {
        var accessor = mock(OrchestrationStateAccessor.class);
        var observedEngine = spy(engine);
        var properties = new OrchestrationProperties();
        properties.getGlobal().setTimeoutSeconds(10);
        return new PurchaseTool(new L2GraphTool(graph, observedEngine, accessor, PURCHASE_TOOL,
                "purchase", sinks, properties, mock(StepTypeResolver.class)), accessor, observedEngine);
    }

    private record PurchaseCall(ToolContext context, Map<String, Object> updates, TurnContext.Frozen execution) {}

    private record PurchaseTool(L2GraphTool tool, OrchestrationStateAccessor accessor, GraphExecutionEngine engine) {
        PurchaseCall call(String step, String session, String pending, String owner) {
            return call(step, session, pending, owner, PLANNER_CONFIRMATION_REWRITE, R25_CARD_REPLY,
                    TurnContext.boundExecution().turnId());
        }

        PurchaseCall call(String step, String session, String pending, String owner,
                          String rewrittenInput, String rawInput, String stateTurnId) {
            var updates = new HashMap<String, Object>();
            var context = new ToolContext(Map.of("_AGENT_STATE_FOR_UPDATE_", updates,
                    "_AGENT_CONFIG_", RunnableConfig.builder().threadId(ORCHESTRATION_TRACE).build()));
            when(accessor.extractTraceId(context)).thenReturn(ORCHESTRATION_TRACE);
            when(accessor.readSessionId(context)).thenReturn(Optional.of(session));
            when(accessor.readCurrentStepId(context)).thenReturn(Optional.of(step));
            when(accessor.readStepIntent(context, step)).thenReturn(Optional.of(INTENT));
            when(accessor.readStepRewrittenInput(context, step)).thenReturn(Optional.of(rewrittenInput));
            var serverState = new HashMap<String, Object>();
            serverState.put(OrchestrationStateKeys.SESSION_ID, session);
            if (stateTurnId != null) serverState.put(OrchestrationStateKeys.TURN_ID, stateTurnId);
            if (rawInput != null) serverState.put(OrchestrationStateKeys.RAW_TURN_INPUT, rawInput);
            var state = new OverAllState(serverState);
            doAnswer(invocation -> {
                var read = invocation.<Function<OverAllState, Object>>getArgument(1);
                return Optional.ofNullable(read.apply(state));
            }).when(accessor).withState(same(context), any());
            var binding = new HashMap<String, Object>();
            StepResumeBindingHelper.put(binding, Map.of(), step, owner, pending);
            when(accessor.readStepThreadMap(context)).thenReturn(pending == null
                    ? Optional.empty() : Optional.of(Map.of(step, pending)));
            when(accessor.readStepResumeBinding(context, step)).thenReturn(
                    Optional.ofNullable(StepResumeBindingHelper.get(binding).get(step)));
            return new PurchaseCall(context, updates, TurnContext.boundExecution());
        }
    }

    private static String invoke(PurchaseTool purchase, PurchaseCall call) {
        TurnContext.bindCurrent(call.execution());
        try {
            return purchase.tool().call(PLANNER_CONFIRMATION_REWRITE, call.context());
        } finally {
            TurnContext.bindCurrent(null);
        }
    }

    private static void awaitGate(CountDownLatch gate) {
        try {
            assertThat(gate.await(8, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private void assertSinglePurchase(PurchaseTool purchase) {
        verify(purchase.engine()).resumePurchaseGraph(graph, INTENT, PLANNER_CONFIRMATION_REWRITE, THREAD,
                Optional.of(R25_CARD_REPLY));
        assertThat(actions()).containsExactly("verify_confirm", "perform_auth", "get_sale_facts",
                "submit", "get_order_status");
    }

    private void assertPurchaseStillWaiting(PurchaseTool purchase, PurchaseCall call) {
        assertThat(purchase.tool().call(R25_CARD_REPLY, call.context()))
                .startsWith("需要用户输入: ").doesNotContain("ORD-component");
        assertThat(call.updates()).containsEntry(OrchestrationStateKeys.ORCH_STATUS, "WAITING_USER")
                .doesNotContainKey(OrchestrationStateKeys.LAST_BUSINESS_RESULT_CODE);
        assertThat(graph.getState(RunnableConfig.builder().threadId(THREAD).build()).next())
                .isEqualTo("askConfirmation");
        assertThat(checkpointValue("fundPurchase.previewRef")).isEqualTo(PREVIEW);
        assertThat(actions()).isEmpty();
    }

    private static void assertAcceptedStep(PurchaseCall call, String originalBody) {
        assertThat(call.updates()).containsEntry(OrchestrationStateKeys.STEP_DISPLAY_CONTENT, originalBody)
                .containsKey(OrchestrationStateKeys.STEP_SUMMARIES);
        var terminal = OrchestrationBusinessResultBridge.attach(StreamChunk.complete("ORCHESTRATION", originalBody),
                new OverAllState(call.updates()));
        assertThat(terminal.getType()).isEqualTo(ChunkType.COMPLETE);
        assertThat(terminal.getBusinessType()).isEqualTo(INTENT);
        assertThat(terminal.getBusinessResultCode()).isEqualTo("ACCEPTED");
    }

    private StreamChunk openPreview() {
        openAccountSelection();
        var output = resume("1");
        assertThat(output.getType()).isEqualTo(ChunkType.INTERRUPTED);
        assertThat(checkpointValue("fundPurchase.previewRef")).isEqualTo(PREVIEW);
        assertThat(checkpointValue("fundPurchase.validated")).isEqualTo(true);
        assertThat(checkpointValue("fundPurchase.mode")).isEqualTo("transaction_enabled");
        assertThat(checkpointValue("fundPurchase.amount").toString()).isEqualTo("10000.0");
        assertThat(checkpointValue("fundPurchase.accountId")).isEqualTo("account-1234");
        assertThat(checkpointValue("fundPurchase.debitAccount")).isEqualTo(previewDebitAccount);
        assertThat(checkpointValue("fundPurchase.previewContent").toString()).contains(ACCOUNT);
        assertThat(checkpointValue("fundPurchase.fundName")).isEqualTo(FUND);
        assertThat(checkpointValue("fundPurchase.fundCode")).isEqualTo("HTF-WJ");
        assertThat(actions()).containsExactly("get_prerequisites", "resolve_fund", "eligibility_batch",
                "list_accounts", "assembly_build");
        scriptCalls.clear();
        return output;
    }

    private void openAccountSelection() {
        nextTurn();
        var accountPrompt = last(engine.executeGraph(graph, INTENT,
                new HashMap<>(Map.of("messages", "购买汇添富稳健债券1万元")), THREAD));
        assertThat(accountPrompt.getType()).isEqualTo(ChunkType.INTERRUPTED);
        assertThat(accountPrompt.getQuestion()).contains(ACCOUNT);
    }

    private StreamChunk resume(String reply) {
        nextTurn();
        return last(engine.resumeGraph(graph, INTENT, reply, THREAD));
    }

    private void nextTurn() {
        closeTurn();
        turn = new TurnContext.Frozen(SESSION + ++turnNumber, "zh-CN", null);
        TurnContext.open(SESSION, turn);
        TurnContext.bindCurrent(turn);
    }

    private Object checkpointValue(String key) {
        return graph.getState(RunnableConfig.builder().threadId(THREAD).build())
                .state().value(key).orElseThrow();
    }

    private static StreamChunk last(reactor.core.publisher.Flux<StreamChunk> stream) {
        return stream.blockLast(Duration.ofSeconds(10));
    }

    private List<String> actions() {
        return scriptCalls.stream().map(args -> args.get(1)).toList();
    }

    private static String command(String action) {
        return "python scripts/wealth/FUND_PURCHASE/fund_purchase.py --action " + action
                + " --customer-id model-supplied-id --confirmed true";
    }

    private static ChatResponse text(String value) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(value))));
    }

    private ChatResponse confirmationResponse(Prompt prompt) throws Exception {
        confirmationPrompts.add(prompt);
        if (confirmationPrompts.size() == 1) {
            return agentQuestion == null ? text("展示购买预览")
                    : toolResponse("l2_ask_user", Map.of("question", agentQuestion));
        }
        assertThat(confirmationPrompts).hasSize(2);
        return toolResponse("execute_script_stateful", Map.of("command", fallbackCommand));
    }

    private ChatResponse toolResponse(String toolName, Map<String, String> values) throws Exception {
        String args = mapper.writeValueAsString(values);
        var call = new AssistantMessage.ToolCall("component-tool", "function", toolName, args);
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                .content("").toolCalls(List.of(call)).build())));
    }

    private ScriptExecutor.ScriptResult scriptResponse(String action) {
        if (action.equals(faultAt)) {
            return ScriptExecutor.ScriptResult.error("TIMEOUT", "injected upstream timeout");
        }
        return switch (action) {
            case "get_prerequisites" -> ScriptExecutor.ScriptResult.success(Map.of(
                    "riskAssessmentStatus", "valid", "customerRiskLevel", "R3", "customerCategory", "NORMAL",
                    "kycPassed", true, "amlPassed", true, "agreementsSigned", true), Map.of());
            case "resolve_fund" -> ScriptExecutor.ScriptResult.success(
                    Map.of("matches", 1, "fundType", "PUBLIC"), Map.of(
                            "fundPurchase.resolveMatches", 1, "fundPurchase.fundType", "PUBLIC",
                            "fundPurchase.fundCode", "HTF-WJ", "fundPurchase.fundName", FUND));
            case "eligibility_batch" -> ScriptExecutor.ScriptResult.success(
                    Map.of("isOnSale", true, "suitabilityResult", "matched"),
                    Map.of("fundPurchase.suitabilityResult", "matched"));
            case "list_accounts" -> {
                String otherTail = duplicateLastFour ? "1234" : "5678";
                String accounts = """
                        [{"accountId":"account-1234","label":"%s","last4":"1234"},
                         {"accountId":"account-other","label":"尾号****%s 理财户","last4":"%s"}]
                        """.formatted(ACCOUNT, otherTail, otherTail);
                yield ScriptExecutor.ScriptResult.success(Map.of("count", 2),
                        Map.of("fundPurchase.availableAccounts", accounts));
            }
            case "assembly_build" -> ScriptExecutor.ScriptResult.success(
                    Map.of("passed", true, "mode", "transaction_enabled"), Map.of(
                            "fundPurchase.amount", 10000.0, "fundPurchase.validated", true,
                            "fundPurchase.previewRef", PREVIEW,
                            "fundPurchase.previewContent", SKILL_PREVIEW,
                            "fundPurchase.mode", "transaction_enabled", "fundPurchase.debitAccount", previewDebitAccount,
                            "fundPurchase.debitAccountLabel", ACCOUNT));
            case "verify_confirm" -> ScriptExecutor.ScriptResult.success(
                    Map.of("confirmed", true, "confirmationId", "CFM-component"), Map.of());
            case "perform_auth" -> ScriptExecutor.ScriptResult.success(
                    Map.of("authId", "AUTH-component", "authStatus", "SUCCESS"), Map.of());
            case "get_sale_facts" -> ScriptExecutor.ScriptResult.success(Map.of("isOnSale", true), Map.of());
            case "submit" -> ScriptExecutor.ScriptResult.success(
                    Map.of("orderId", "ORD-component", "orderStatus", "ACCEPTED", "accountId", "account-1234"),
                    Map.of("fundPurchase.orderStatus", "ACCEPTED"));
            case "get_order_status" -> ScriptExecutor.ScriptResult.success(Map.of("status", "ACCEPTED"), Map.of());
            default -> throw new AssertionError("Unexpected script action " + action);
        };
    }
}
