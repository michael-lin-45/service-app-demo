package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.CompiledGraph;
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
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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
    private final InMemorySpanExporter skillTraces = InMemorySpanExporter.create();
    private SdkTracerProvider tracerProvider;
    private boolean failConfirmationModel;
    private GraphExecutionEngine engine;
    private CompiledGraph graph;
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
                .build();
        AgentSpanContext.installTracer(tracerProvider.get("purchase-l2-test"));
        var extract = mock(ChatModel.class);
        when(extract.call(any(Prompt.class))).thenReturn(text(
                "{\"fundName\":\"" + FUND + "\",\"amount\":10000}"));
        var confirmation = mock(ChatModel.class);
        when(confirmation.stream(any(Prompt.class)))
                .thenAnswer(invocation -> failConfirmationModel
                        ? Flux.error(new IllegalStateException("test confirmation provider failure"))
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
        var purchase = new WealthPurchaseGraphConfig(extract, confirmation, MemorySaver::new,
                mapper, registry, null, customer, scripts);
        ReflectionTestUtils.setField(purchase, "skillTracer", tracerProvider.get("purchase-skill-test"));
        graph = purchase.wealthPurchaseGraph();
        engine = new GraphExecutionEngine(registry, mock(ObservabilityMetrics.class), mock(MetricsRegistry.class));
    }

    @AfterEach
    void closeTraceProvider() {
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
    void actualConfirmationSkillEmitsOneScopedSpanAndExactReplyDoesNotEmitAnother() {
        openPreview();

        SpanData skill = assertSkillSpan(StatusCode.OK);
        assertThat(skill.getAttributes().get(AttributeKey.stringKey("ai.span.kind"))).isEqualTo("SKILL");
        assertThat(skill.getAttributes().get(AttributeKey.stringKey("skill.name"))).isEqualTo("fund_purchase_confirmation");

        assertThat(resume(R25_CARD_REPLY).getBusinessResultCode()).isEqualTo("ACCEPTED");
        assertThat(confirmationPrompts).hasSize(1);
        assertSkillSpan(StatusCode.OK);
    }

    @Test
    void confirmationModelFailureClosesTheStartedSkillWithError() {
        nextTurn();
        var account = last(engine.executeGraph(graph, INTENT,
                new HashMap<>(Map.of("messages", "购买汇添富稳健债券1万元")), THREAD));
        assertThat(account.getType()).isEqualTo(ChunkType.INTERRUPTED);

        failConfirmationModel = true;
        assertThat(resume("1").getType()).isEqualTo(ChunkType.ERROR);
        assertSkillSpan(StatusCode.ERROR);
        assertThat(actions()).doesNotContain("submit");
    }

    private SpanData assertSkillSpan(StatusCode result) {
        var spans = skillTraces.getFinishedSpanItems();
        var skills = spans.stream()
                .filter(span -> span.getName().equals("skill:fund_purchase_confirmation"))
                .toList();
        assertThat(skills).as("exported spans %s", spans.stream().map(SpanData::getName).toList()).hasSize(1);
        SpanData skill = skills.get(0);
        assertThat(skill.getStatus().getStatusCode()).isEqualTo(result);
        assertThat(spans).anySatisfy(parent -> {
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
    void orchestrationReusesTheAcceptedOutcomeEvenAfterTheCheckpointIsConsumed() {
        openPreview();
        nextTurn();
        var sinks = new StepResultSinkRegistry();
        var emitted = new ArrayList<StreamChunk>();
        sinks.register(ORCHESTRATION_TRACE).asFlux().subscribe(emitted::add);
        var purchase = orchestrationPurchase(sinks);
        var first = purchase.call(PURCHASE_STEP, SESSION, THREAD, PURCHASE_TOOL);
        var repeat = purchase.call(PURCHASE_STEP, SESSION, THREAD, PURCHASE_TOOL);
        var cleared = purchase.call(PURCHASE_STEP, SESSION, null, PURCHASE_TOOL);

        String original = purchase.tool().call(R32_REWRITTEN_REPLY, first.context());
        assertThat(original).contains("ORD-component");
        assertThat(graph.compileConfig.checkpointSaver().orElseThrow()
                .get(RunnableConfig.builder().threadId(THREAD).build())).isEmpty();
        assertThat(purchase.tool().call(R32_REWRITTEN_REPLY, repeat.context())).isEqualTo(original);
        assertThat(purchase.tool().call(R32_REWRITTEN_REPLY, cleared.context())).isEqualTo(original);
        assertThat(repeat.updates()).isEqualTo(first.updates());
        assertThat(cleared.updates()).isEqualTo(first.updates());
        assertAcceptedStep(repeat, original);
        assertSinglePurchase(purchase);
        assertThat(emitted).filteredOn(chunk -> chunk.getType() == ChunkType.CHUNK &&
                chunk.getContent().contains("ORD-component")).hasSize(1);
        assertThat(emitted).noneMatch(chunk -> chunk.getType() == ChunkType.ERROR);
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
        assertThat(purchase.tool().call(R32_REWRITTEN_REPLY, first.context())).contains("ORD-component");

        if ("turn".equals(boundary)) nextTurn();
        if ("registration".equals(boundary)) {
            sinks.unregister(ORCHESTRATION_TRACE);
            sinks.register(ORCHESTRATION_TRACE);
        }
        var foreign = purchase.call("step".equals(boundary) ? "s-1" : PURCHASE_STEP,
                "session".equals(boundary) ? "other-session" : SESSION,
                "checkpoint".equals(boundary) ? "foreign-checkpoint" : THREAD,
                "owner".equals(boundary) ? "wealth_transfer" : PURCHASE_TOOL);
        assertThatThrownBy(() -> purchase.tool().call(R32_REWRITTEN_REPLY, foreign.context()))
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
        assertThatThrownBy(() -> purchase.tool().call(R32_REWRITTEN_REPLY, invalid.context()))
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
        var first = purchase.call(PURCHASE_STEP, SESSION, THREAD, PURCHASE_TOOL);
        var repeat = purchase.call(PURCHASE_STEP, SESSION, THREAD, PURCHASE_TOOL);

        String original = purchase.tool().call(reply, first.context());
        assertThat(purchase.tool().call(reply, repeat.context())).isEqualTo(original);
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
        verify(purchase.engine()).resumeGraph(graph, INTENT, reply, THREAD);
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
            var updates = new HashMap<String, Object>();
            var context = new ToolContext(Map.of("_AGENT_STATE_FOR_UPDATE_", updates,
                    "_AGENT_CONFIG_", RunnableConfig.builder().threadId(ORCHESTRATION_TRACE).build()));
            when(accessor.extractTraceId(context)).thenReturn(ORCHESTRATION_TRACE);
            when(accessor.readSessionId(context)).thenReturn(Optional.of(session));
            when(accessor.readCurrentStepId(context)).thenReturn(Optional.of(step));
            when(accessor.readStepIntent(context, step)).thenReturn(Optional.of(INTENT));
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
            return purchase.tool().call(R32_REWRITTEN_REPLY, call.context());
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
        verify(purchase.engine()).resumeGraph(graph, INTENT, R32_REWRITTEN_REPLY, THREAD);
        assertThat(actions()).containsExactly("verify_confirm", "perform_auth", "get_sale_facts",
                "submit", "get_order_status");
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
        nextTurn();
        var accountPrompt = last(engine.executeGraph(graph, INTENT,
                new HashMap<>(Map.of("messages", "购买汇添富稳健债券1万元")), THREAD));
        assertThat(accountPrompt.getType()).isEqualTo(ChunkType.INTERRUPTED);
        assertThat(accountPrompt.getQuestion()).contains(ACCOUNT);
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
