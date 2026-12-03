package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.AgentHook;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.alibaba.cloud.ai.graph.agent.hook.HookPositions;
import com.alibaba.cloud.ai.graph.agent.tool.StateAwareToolCallback;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.mobileagent.app.execution.AgentCancellationInterceptors;
import com.mobileagent.app.execution.GraphExecutionEngine;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.skills.registry.SkillRegistry;
import com.alibaba.cloud.ai.graph.skills.registry.filesystem.FileSystemSkillRegistry;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.config.BankingCustomerProperties;
import com.mobileagent.app.observability.AgentTracers;
import com.mobileagent.app.observability.SkillInvocationTrace;
import com.mobileagent.app.observability.trace.GraphDefinitionRegistry;
import com.mobileagent.app.observability.trace.GraphTraceLifecycleListener;
import io.opentelemetry.api.trace.Tracer;
import com.mobileagent.app.i18n.AppLocale;
import com.mobileagent.app.i18n.Messages;
import com.mobileagent.app.i18n.ProductView;
import com.mobileagent.app.memory.SubGraphCheckpointSaverConfig;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import com.mobileagent.app.tools.ScriptProcessSupport;
import com.mobileagent.app.util.SafeLogPayload;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.template.NoOpTemplateRenderer;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.mobileagent.app.execution.CancellableNode.node_async;

/**
 * 理财（基金）购买 Graph — 确定性管道架构
 *
 * <p><b>设计原则：确定性管道为主，ReactAgent 仅用于对话。</b>
 * <ul>
 *   <li>eligibility/assembly/verification 全部改为确定性节点（消除 LLM 调用）</li>
 *   <li>只有 confirmationSkill 保留 ReactAgent（复述完整性判断需要 NLU）</li>
 *   <li>风险评估前置门（独立于 Skill，§5）</li>
 *   <li>auth/submit 确定性（LLM 不接触凭证）</li>
 * </ul>
 *
 * <h3>节点流程</h3>
 * <pre>
 * START → extractParams → paramRouter → askFundName
 *   → riskCheckNode → GATE_RISK_CHECK（风险评估前置门）
 *       valid → resolveFundNode → GATE_FUND_RESOLVE
 *           SINGLE → batchEligibilityNode → GATE_ELIGIBILITY
 *           MULTI → askFundChoice → batchEligibilityNode
 *           NONE → askFundNameRetry → resolveFundNode
 *       missing → askRiskWillingness → [risk assessment] → riskCheckNode
 *   → GATE_ELIGIBILITY(matched) → amountRouter
 *       HAS_AMOUNT → listAccountsNode → GATE_ACCOUNTS
 *       NO_AMOUNT → askAmount → listAccountsNode
 *   → GATE_ACCOUNTS
 *       SINGLE → batchAssemblyNode → GATE_MODE
 *       MULTI → askDebitAccount → batchAssemblyNode
 *   → GATE_MODE(transaction_enabled) → prepareConfirmationInput → confirmationSkill(ReactAgent)
 *   → askConfirmation → verifyConfirmation → GATE_DOUBLE_CHECK → authNode
 *   → submitNode → getOrderStatusNode → formatResult → END
 *   fail_node → END
 * </pre>
 */
@Slf4j
@Configuration
public class WealthPurchaseGraphConfig extends AbstractGraphConfig {

    private static final String SCRIPT = "scripts/wealth/FUND_PURCHASE/fund_purchase.py";
    private static final String SKILLS_DIRECTORY = "skills/wealth/FUND_PURCHASE";
    private static final String CONFIRMATION_METHOD = "fundPurchase.confirmationMethod";
    private static final String CONFIRMATION_REQUESTED = "fundPurchase.confirmationRequested";
    private static final String CONFIRMED = "fundPurchase.confirmed";
    private static final String CONFIRMATION_ID = "fundPurchase.confirmationId";
    private static final String AMOUNT_NUMBER = "(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.[0-9]+)?";
    private static final String FIELD_SEPARATOR = "\\h*(?:[,，;；]|\\R)\\s*";
    private static final Pattern STRUCTURED_CONFIRMATION = Pattern.compile(
            "基金名称\\h*[:：]\\h*(?<fund>[^,，;；\\r\\n]+)" + FIELD_SEPARATOR
                    + "购买金额\\h*[:：]\\h*(?<amount>" + AMOUNT_NUMBER + ")\\h*元" + FIELD_SEPARATOR
                    + "扣款账户\\h*[:：]\\h*(?<account>[^\\r\\n]+)");
    private static final Pattern STRUCTURED_CONFIRMATION_START = Pattern.compile("^基金名称\\h*[:：]");
    private static final Pattern SHARED_CARD_CONFIRMATION = Pattern.compile(
            "(?<fund>[^,，\\r\\n]+)，购买\\h*(?<amount>[0-9]+(?:\\.[0-9]{1,2})?)\\h*元，"
                    + "扣款账户尾号\\h*(?<last4>[0-9]{4})");
    private static final Pattern SHARED_CARD_FRAGMENT = Pattern.compile(
            "扣款账户\\h*尾号|(?:^|[,，])\\h*(?:购买|扣款账户)\\h*$"
                    + "|[,，]\\h*购买\\h*[0-9]|^购买\\h*[0-9.]+元?$");
    private static final Pattern SHARED_CARD_FUND_DECORATION = Pattern.compile(
            "[（(][^）)]*[）)]|\\s+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern PREVIEW_ACCOUNT = Pattern.compile("(?m)^扣款账户:\\h*(?<label>[^\\r\\n]+)$");
    private static final Pattern PREVIEW_LAST_FOUR = Pattern.compile("^尾号\\h*\\**([0-9]{4})(?:\\h+[^0-9]+)?$");
    private static final Pattern ACCOUNT_LABEL_SPACING = Pattern.compile("^尾号\\h+");
    private static final Set<String> SIMPLE_CONSENT = Set.of(
            "确认", "好的", "好", "可以", "继续", "帮我办了", "confirm", "ok", "sure", "yes", "continue");

    private final SubGraphRegistry subGraphRegistry;
    private final ScriptExecutor scriptExecutor;
    private final BankingCustomerProperties customerProps;
    private final ChatModel purchaseChatModel;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.micrometer.core.instrument.MeterRegistry skillMetrics;
    private Tracer skillTracer;

    @Autowired
    void configureSkillTracer(AgentTracers tracers) {
        skillTracer = tracers.graph();
    }
    @org.springframework.beans.factory.annotation.Autowired
    private com.mobileagent.app.observability.SpringToolExecutionMetrics toolMetrics;
    @org.springframework.beans.factory.annotation.Value("${bank.wealth.confirmation.skills-directory:skills/wealth/FUND_PURCHASE}")
    private String confirmationSkillsDirectory = SKILLS_DIRECTORY;

    private com.mobileagent.app.observability.PurchaseFunnelPublisher purchaseFunnel;

    @org.springframework.beans.factory.annotation.Autowired
    void configurePurchaseFunnel(
            @org.springframework.beans.factory.annotation.Value("${bank.purchase-funnel.platform-url:${observability.session.backend-url:}}") String platformUrl,
            @org.springframework.beans.factory.annotation.Value("${bank.purchase-funnel.outbox-dir:data/purchase-funnel-outbox}") String directory) {
        purchaseFunnel = com.mobileagent.app.observability.PurchaseFunnelPublisher.fromEnvironment(
                platformUrl, "mbank-demo", "mobile-ai-bank-agent", java.nio.file.Path.of(directory));
    }

    @jakarta.annotation.PreDestroy
    void closePurchaseFunnel() {
        if (purchaseFunnel != null) purchaseFunnel.close();
    }

    private final Set<String> submittedPreviewRefs = ConcurrentHashMap.newKeySet();

    @Autowired
    public WealthPurchaseGraphConfig(
            @Qualifier("paramExtractChatModel") ChatModel chatModel,
            @Qualifier("wealthPurchaseChatModel") ChatModel purchaseChatModel,
            SubGraphCheckpointSaverConfig.SubGraphCheckpointSaverFactory subGraphCheckpointSaverFactory,
            ObjectMapper objectMapper,
            SubGraphRegistry subGraphRegistry,
            MemorySessionStateStoreAdapter adapter,
            BankingCustomerProperties customerProps) {
        // ★ 0916：不再用 System.getProperty("user.dir")。云端 WorkingDirectory=/opt/bank/app
        //   而 scripts/ 在源码树里 ⇒ 根目录错，且 resolveUnderScripts 对不存在的路径不报错。
        this(chatModel, purchaseChatModel, subGraphCheckpointSaverFactory, objectMapper, subGraphRegistry,
                adapter, customerProps, new ScriptExecutor(ScriptProcessSupport.resolveProjectRoot().toString()));
    }

    WealthPurchaseGraphConfig(ChatModel chatModel, ChatModel purchaseChatModel,
                              SubGraphCheckpointSaverConfig.SubGraphCheckpointSaverFactory checkpointSaverFactory,
                              ObjectMapper objectMapper, SubGraphRegistry subGraphRegistry,
                              MemorySessionStateStoreAdapter adapter, BankingCustomerProperties customerProps,
                              ScriptExecutor scriptExecutor) {
        super(chatModel, objectMapper, checkpointSaverFactory, adapter);
        this.subGraphRegistry = subGraphRegistry;
        this.scriptExecutor = scriptExecutor;
        this.customerProps = customerProps;
        this.purchaseChatModel = purchaseChatModel;
    }

    private String getCustomerId() {
        return customerProps.getCustomerId();
    }

    @Override
    protected String getGraphName() { return "WealthPurchaseGraph"; }

    @Override
    protected String getCancelDetectionContext() { return "正在向用户询问基金购买信息"; }

    @Override
    protected List<String> getCancelKeywords() {
        List<String> keywords = new ArrayList<>(super.getCancelKeywords());
        keywords.addAll(List.of("不买了", "取消购买", "不想买了", "不用买了", "不评估了"));
        return keywords;
    }

    @Override
    protected KeyStrategyFactory createKeyStrategyFactory() {
        KeyStrategyFactory base = super.createKeyStrategyFactory();
        return () -> {
            Map<String, KeyStrategy> strategies = base.apply();
            strategies.put("messages", new ReplaceStrategy());
            return strategies;
        };
    }

    // ==================== State Key 注册 ====================

    @Override
    protected void registerCustomKeys(Map<String, KeyStrategy> strategies) {
        strategies.put("fundPurchase.customerId", new ReplaceStrategy());
        strategies.put("fundPurchase.fundName", new ReplaceStrategy());
        strategies.put("fundPurchase.fundCode", new ReplaceStrategy());
        strategies.put("fundPurchase.trustedFlowId", new ReplaceStrategy());
        strategies.put("fundPurchase.fundType", new ReplaceStrategy());
        strategies.put("fundPurchase.productRiskLevel", new ReplaceStrategy());
        strategies.put("fundPurchase.isOnSale", new ReplaceStrategy());
        strategies.put("fundPurchase.minAmount", new ReplaceStrategy());
        strategies.put("fundPurchase.amount", new ReplaceStrategy());
        strategies.put("fundPurchase.kycPassed", new ReplaceStrategy());
        strategies.put("fundPurchase.amlPassed", new ReplaceStrategy());
        strategies.put("fundPurchase.agreementsSigned", new ReplaceStrategy());
        strategies.put("fundPurchase.riskAssessmentStatus", new ReplaceStrategy());
        strategies.put("fundPurchase.customerRiskLevel", new ReplaceStrategy());
        strategies.put("fundPurchase.customerCategory", new ReplaceStrategy());
        strategies.put("fundPurchase.suitabilityResult", new ReplaceStrategy());
        strategies.put("fundPurchase.resolveMatches", new ReplaceStrategy());
        strategies.put("fundPurchase.resolveCandidates", new ReplaceStrategy());
        // 目录已知但不在购买表的产品（股票/保险/黄金等）→ 受控终态，不再进入"重输基金名"循环
        strategies.put("fundPurchase.unsupportedProduct", new ReplaceStrategy());
        // 稳定的拒绝原因码（NOT_FOUND / DISPLAY_ONLY / NOT_SUPPORTED_ONLINE / OFF_SALE /
        // NEED_CHOICE / BELOW_MIN / SUITABILITY_MISMATCH / LOOKUP_FAILED），供前端与报告区分状态。
        // 词表与 Jiuwen 购买语义对齐；本栈多出的失败态（金额规则、KYC/AML、风控、授权、提交等）单列，不静默改名。
        strategies.put("fundPurchase.rejectCode", new ReplaceStrategy());
        strategies.put("risk.ageRange", new ReplaceStrategy());
        strategies.put("risk.incomeStability", new ReplaceStrategy());
        strategies.put("risk.investmentExperience", new ReplaceStrategy());
        strategies.put("risk.lossTolerance", new ReplaceStrategy());
        strategies.put("fundPurchase.accountId", new ReplaceStrategy());
        strategies.put("fundPurchase.accountLabel", new ReplaceStrategy());
        strategies.put("fundPurchase.debitAccount", new ReplaceStrategy());
        strategies.put("fundPurchase.accountBalance", new ReplaceStrategy());
        strategies.put("fundPurchase.availableAccounts", new ReplaceStrategy());
        strategies.put("fundPurchase.validated", new ReplaceStrategy());
        strategies.put("fundPurchase.subscriptionFee", new ReplaceStrategy());
        // 费率与费用是两个量：subscriptionRate 是比率（0.0012 → 0.12%），
        // subscriptionFee 是金额（元）。早先只存了金额却按「费率」展示，见 formatResultNode。
        strategies.put("fundPurchase.subscriptionRate", new ReplaceStrategy());
        strategies.put("fundPurchase.totalFee", new ReplaceStrategy());
        strategies.put("fundPurchase.previewRef", new ReplaceStrategy());
        strategies.put("fundPurchase.previewContent", new ReplaceStrategy());
        strategies.put("fundPurchase.mode", new ReplaceStrategy());
        strategies.put(CONFIRMATION_ID, new ReplaceStrategy());
        strategies.put(CONFIRMED, new ReplaceStrategy());
        strategies.put(CONFIRMATION_METHOD, new ReplaceStrategy());
        strategies.put(CONFIRMATION_REQUESTED, new ReplaceStrategy());
        strategies.put(GraphExecutionEngine.ORCHESTRATED_PURCHASE_REPLY, new ReplaceStrategy());
        strategies.put("fundPurchase.authId", new ReplaceStrategy());
        strategies.put("fundPurchase.authStatus", new ReplaceStrategy());
        strategies.put("fundPurchase.orderId", new ReplaceStrategy());
        strategies.put("fundPurchase.orderStatus", new ReplaceStrategy());
        strategies.put("confirmation_result", new ReplaceStrategy());
    }

    // ==================== Graph 构建 ====================

    @Bean("wealthPurchaseGraph")
    public CompiledGraph wealthPurchaseGraph() throws GraphStateException {
        // --- 唯一的 ReactAgent：confirmationSkill ---
        L2AskUserTool l2AskUser = new L2AskUserTool();

        SkillRegistry skillRegistry = FileSystemSkillRegistry.builder()
                .projectSkillsDirectory(confirmationSkillsDirectory)
                .build();
        String customerId = getCustomerId();
        String confirmationInstruction = loadSkillContent(skillRegistry, "confirmation", customerId, false);
        String englishConfirmationInstruction = loadSkillContent(skillRegistry, "confirmation", customerId, true);

        ReactAgent confirmationAgent = ReactAgent.builder()
                .name("confirmationSkill").model(purchaseChatModel)
                .interceptors(AgentCancellationInterceptors.model(
                        com.mobileagent.app.i18n.PromptRole.OPERATION,
                        confirmationInstruction, englishConfirmationInstruction),
                    AgentCancellationInterceptors.tool())
                .instruction(confirmationInstruction)
                .templateRenderer(new NoOpTemplateRenderer())
                .tools(new ConfirmationRequestTool(objectMapper), l2AskUser)
                .hooks(List.of(new L2QuestionHook(CONFIRMATION_REQUESTED), new ConfirmationSkillMetrics(skillMetrics, skillTracer)))
                .outputKey("confirmation_result").build();
        var verifyConfirmation = node_async(this::verifyConfirmationNode);

        // --- paramRouter 边 ---
        Map<String, String> paramEdges = new HashMap<>(Map.of(
                "ASK_FUND_NAME", "askFundName",
                "ALL_GOOD", "riskCheckNode"));
        addCancelEdge(paramEdges);

        // --- 构建图 ---
        StateGraph graph = new StateGraph(createKeyStrategyFactory())
                // 参数收集
                .addNode("extractParams", node_async(this::extractParamsNode))
                .addNode("paramRouter", node_async(this::paramRouterNode))
                .addNode("askFundName", askNode("askFundName", this::askFundNameLogic))
                // 风险评估前置门
                .addNode("riskCheckNode", node_async(this::riskCheckNode))
                .addNode("askRiskWillingness", askNode("askRiskWillingness", this::askRiskWillingnessLogic))
                .addNode("askRiskQ1", askNode("askRiskQ1", s -> RiskAssessmentSubgraphBuilder.askRiskQuestion(s, RiskAssessmentSubgraphBuilder.KEY_AGE_RANGE, RiskAssessmentSubgraphBuilder.Q2_INCOME)))
                .addNode("askRiskQ2", askNode("askRiskQ2", s -> RiskAssessmentSubgraphBuilder.askRiskQuestion(s, RiskAssessmentSubgraphBuilder.KEY_INCOME, RiskAssessmentSubgraphBuilder.Q3_EXP)))
                .addNode("askRiskQ3", askNode("askRiskQ3", s -> RiskAssessmentSubgraphBuilder.askRiskQuestion(s, RiskAssessmentSubgraphBuilder.KEY_EXP, RiskAssessmentSubgraphBuilder.Q4_LOSS)))
                .addNode("askRiskQ4", askNode("askRiskQ4", s -> RiskAssessmentSubgraphBuilder.askRiskQuestion(s, RiskAssessmentSubgraphBuilder.KEY_LOSS, null)))
                .addNode("riskScoringNode", node_async(this::riskScoringNode))
                .addNode("declineNode", node_async(this::declineNodeLogic))
                // 确定性管道：基金解析 + 准入评估
                .addNode("resolveFundNode", node_async(this::resolveFundNode))
                .addNode("askFundChoice", askNode("askFundChoice", this::askFundChoiceLogic))
                .addNode("askFundNameRetry", askNode("askFundNameRetry", this::askFundNameRetryLogic))
                .addNode("batchEligibilityNode", node_async(this::batchEligibilityNode))
                // 确定性管道：交易组装
                .addNode("amountRouter", node_async(this::amountRouterNode))
                .addNode("askAmount", askNode("askAmount", this::askAmountLogic))
                .addNode("listAccountsNode", node_async(this::listAccountsNode))
                .addNode("askDebitAccount", askNode("askDebitAccount", this::askDebitAccountLogic))
                .addNode("batchAssemblyNode", node_async(this::batchAssemblyNode))
                .addNode("askAmountRetry", askNode("askAmountRetry", this::askAmountRetryLogic))
                // confirmation ReactAgent
                .addNode("prepareConfirmationInput", node_async(this::prepareConfirmationInputNode))
                .addNode("confirmationSkill", confirmationAgent.asNode(true, false))
                .addNode("ensureConfirmQuestion", node_async(this::ensureConfirmQuestionNode))
                .addNode("askConfirmation", askNode("askConfirmation", this::askFromQuestionLogic))
                .addNode("verifyConfirmation", (state, config) -> {
                    // The SDK afterAgent callback can run before its embedded result stream terminates.
                    SkillInvocationTrace.from(config).ifPresent(SkillInvocationTrace::complete);
                    return verifyConfirmation.apply(state, config);
                })
                // 确定性安全节点
                .addNode("authNode", node_async(this::authNode))
                .addNode("submitNode", node_async(this::submitNode))
                .addNode("getOrderStatusNode", node_async(this::getOrderStatusNode))
                .addNode("formatResult", node_async(this::formatResultNode))
                .addNode("fail_node", node_async(this::failNodeLogic))
                // 固定边
                .addEdge(START, "extractParams")
                .addEdge("extractParams", "paramRouter")
                .addEdge("askRiskQ1", "askRiskQ2")
                .addEdge("askRiskQ2", "askRiskQ3")
                .addEdge("askRiskQ3", "askRiskQ4")
                .addEdge("askRiskQ4", "riskScoringNode")
                .addEdge("riskScoringNode", "riskCheckNode")
                .addEdge("declineNode", END)
                .addEdge("askFundChoice", "batchEligibilityNode")
                .addEdge("askFundNameRetry", "resolveFundNode")
                .addEdge("askAmount", "listAccountsNode")
                .addEdge("askDebitAccount", "batchAssemblyNode")
                .addEdge("askAmountRetry", "batchAssemblyNode")
                .addEdge("prepareConfirmationInput", "confirmationSkill")
                .addEdge("ensureConfirmQuestion", "askConfirmation")
                .addEdge("getOrderStatusNode", "formatResult")
                .addEdge("formatResult", END)
                .addEdge("fail_node", END);

        addCancelNode(graph);
        addAskConditionalEdges(graph, "askFundName");

        // --- 条件边 ---

        // paramRouter
        graph.addConditionalEdges("paramRouter", createCancelAwareRouter(), paramEdges);

        // GATE_RISK_CHECK
        graph.addConditionalEdges("riskCheckNode",
                edge_async(state -> {
                    String output = getStringValue(state, "_outputContent");
                    if (output != null && !output.isEmpty()) return "PREREQS_FAIL";
                    String risk = getStringValue(state, "fundPurchase.riskAssessmentStatus");
                    return "valid".equals(risk) ? "VALID" : "NEEDS_RISK";
                }),
                Map.of("VALID", "resolveFundNode", "NEEDS_RISK", "askRiskWillingness", "PREREQS_FAIL", "fail_node"));

        // GATE_WILLINGNESS
        graph.addConditionalEdges("askRiskWillingness",
                edge_async(state -> {
                    String input = getLatestInput(state);
                    if (input == null || input.isEmpty()) return "WAIT";
                    String lower = input.toLowerCase().trim();
                    if (lower.contains("不") || lower.contains("算") || lower.contains("取消") || lower.contains("skip"))
                        return "NO";
                    return "YES";
                }),
                Map.of("YES", "askRiskQ1", "NO", "declineNode", "WAIT", END));

        // GATE_FUND_RESOLVE
        graph.addConditionalEdges("resolveFundNode",
                edge_async(state -> {
                    String matchesStr = getStringValue(state, "fundPurchase.resolveMatches");
                    int matches = 0;
                    try { matches = Integer.parseInt(matchesStr); } catch (Exception ignored) {}
                    String fundType = getStringValue(state, "fundPurchase.fundType");
                    if (matches == 1 && !"PUBLIC".equals(fundType)) return "UNSUPPORTED";
                    if (matches == 0) {
                        boolean unsupported = Boolean.TRUE.equals(
                                state.value("fundPurchase.unsupportedProduct").orElse(false));
                        return unsupported ? "UNSUPPORTED" : "NONE";
                    }
                    if (matches > 1) return "MULTI";
                    if (matches == 1) return "SINGLE";
                    return "ERROR";
                }),
                Map.of("SINGLE", "batchEligibilityNode", "MULTI", "askFundChoice",
                       "NONE", "askFundNameRetry", "UNSUPPORTED", "fail_node", "ERROR", "fail_node"));

        // GATE_ELIGIBILITY
        graph.addConditionalEdges("batchEligibilityNode",
                edge_async(state -> {
                    String output = getStringValue(state, "_outputContent");
                    if (output != null && !output.isEmpty()) return "FAIL";
                    String suit = getStringValue(state, "fundPurchase.suitabilityResult");
                    return "matched".equals(suit) ? "MATCHED" : "FAIL";
                }),
                Map.of("MATCHED", "amountRouter", "FAIL", "fail_node"));

        // amountRouter
        graph.addConditionalEdges("amountRouter",
                edge_async(state -> {
                    if (hasQuestion(state)) return "ASK";
                    return "PROCEED";
                }),
                Map.of("ASK", "askAmount", "PROCEED", "listAccountsNode"));

        // GATE_ACCOUNTS — 按账户数量路由（不检查 _question，多账户时 listAccountsNode 已设置 _question 供 askDebitAccount 显示）
        graph.addConditionalEdges("listAccountsNode",
                edge_async(state -> {
                    String accounts = getStringValue(state, "fundPurchase.availableAccounts");
                    if (accounts == null || accounts.isEmpty()) return "NONE";
                    int count = accounts.split("accountId").length - 1;
                    if (count <= 0) return "NONE";
                    return count == 1 ? "SINGLE" : "MULTI";
                }),
                Map.of("SINGLE", "batchAssemblyNode", "MULTI", "askDebitAccount", "NONE", "fail_node"));

        // batchAssemblyNode: 验证失败 → 重试，成功 → GATE_MODE
        graph.addConditionalEdges("batchAssemblyNode",
                edge_async(state -> {
                    if (hasQuestion(state)) return "RETRY";
                    String mode = getStringValue(state, "fundPurchase.mode");
                    return "transaction_enabled".equals(mode) ? "PROCEED" : "FAIL";
                }),
                Map.of("RETRY", "askAmountRetry", "PROCEED", "prepareConfirmationInput", "FAIL", "fail_node"));

        // GATE_DOUBLE_CHECK
        graph.addConditionalEdges("askConfirmation",
                edge_async(state -> isCancelled(state) ? "CANCEL"
                        : state.value(CONFIRMATION_METHOD, "RETRY")),
                Map.of("CANCEL", "cancelExecution", "EXACT", "verifyConfirmation",
                        "REVIEW", "confirmationSkill", "RETRY", "ensureConfirmQuestion"));
        graph.addEdge("confirmationSkill", "verifyConfirmation");
        graph.addConditionalEdges("verifyConfirmation",
                edge_async(state -> confirmationNext(
                        (Boolean) state.value(CONFIRMED).orElse(false),
                        (Boolean) state.value("fundPurchase.validated").orElse(false))),
                Map.of("NEED_CONFIRM", "ensureConfirmQuestion", "PASS", "authNode"));

        // authNode
        graph.addConditionalEdges("authNode",
                edge_async(state -> {
                    Boolean isFinal = (Boolean) state.value("_isFinal").orElse(false);
                    return isFinal ? "FAILED" : "OK";
                }),
                Map.of("OK", "submitNode", "FAILED", "fail_node"));

        // submitNode
        graph.addConditionalEdges("submitNode",
                edge_async(state -> {
                    Boolean isFinal = (Boolean) state.value("_isFinal").orElse(false);
                    return isFinal ? "FAILED" : "OK";
                }),
                Map.of("OK", "getOrderStatusNode", "FAILED", "fail_node"));

        // --- 编译 ---
        GraphDefinitionRegistry.register(getGraphName(), graph); // 0906 P1-1：图定义快照（B-3 解法）
        CompiledGraph compiled = graph.compile(createInterruptCompileConfig());
        subGraphRegistry.bindGraph("WEALTH_PURCHASE", compiled);
        log.info("[WealthPurchaseGraph] Compiled: deterministic pipeline + confirmationSkill ReactAgent");
        return compiled;
    }

    // ==================== 参数提取 ====================

    private Map<String, Object> extractParamsNode(OverAllState state) {
        Map<String, Object> cancelResult = cancelAwareExtractParams(state);
        if (cancelResult != null) return cancelResult;
        String userInput = getLatestInput(state);
        Map<String, Object> result = new HashMap<>();
        result.put("fundPurchase.customerId", getCustomerId());
        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            mergeExtractedWithoutOverwrite(result, extracted, state);
        } catch (Exception e) {
            log.error("[WealthPurchaseGraph.extractParams] LLM extraction failed", e);
        }
        return result;
    }

    private Map<String, Object> paramRouterNode(OverAllState state) {
        Map<String, Object> cancelResult = cancelAwareParamRouter(state);
        if (cancelResult != null) return cancelResult;
        String fundName = getStringValue(state, "fundPurchase.fundName");
        Map<String, Object> result = new HashMap<>();
        if (fundName == null || fundName.isEmpty()) {
            result.put("_question", Messages.get("purchase.askFundName", turnLocale(state)));
            result.put("_paramName", "ASK_FUND_NAME");
        } else {
            result.put("_paramName", "ALL_GOOD");
        }
        return result;
    }

    private Map<String, Object> askFundNameLogic(OverAllState state) {
        return askExtractLogic(state, "fundPurchase.fundName", "fundName");
    }

    // ==================== 风险评估前置门 ====================

    private Map<String, Object> riskCheckNode(OverAllState state) {
        long start = System.currentTimeMillis();
        String customerId = customerIdOrFallback(state);
        ScriptExecutor.ScriptResult result = scriptExecutor.execute(SCRIPT,
                "--action", "get_prerequisites", "--customer-id", customerId);
        Map<String, Object> updates = new HashMap<>();
        if (result.isSuccess()) {
            updates.put("fundPurchase.riskAssessmentStatus", result.getString("riskAssessmentStatus"));
            updates.put("fundPurchase.customerRiskLevel", result.getString("customerRiskLevel"));
            updates.put("fundPurchase.customerCategory", result.getString("customerCategory"));
            updates.put("fundPurchase.kycPassed", result.getBool("kycPassed"));
            updates.put("fundPurchase.amlPassed", result.getBool("amlPassed"));
            updates.put("fundPurchase.agreementsSigned", result.getBool("agreementsSigned"));
            // 检查前置条件（KYC/AML/协议/类别）
            String locale = turnLocale(state);
            if (!result.getBool("kycPassed") || !result.getBool("amlPassed")) {
                updates.put("fundPurchase.rejectCode", !result.getBool("kycPassed") ? "KYC_FAILED" : "AML_FAILED");
                updates.put("_outputContent", Messages.get(!result.getBool("kycPassed")
                        ? "purchase.kycFailed" : "purchase.amlFailed", locale));
            } else if (!result.getBool("agreementsSigned")) {
                updates.put("fundPurchase.rejectCode", "AGREEMENT_MISSING");
                updates.put("_outputContent", Messages.get("purchase.agreementMissing", locale));
            } else if ("RESTRICTED".equals(result.getString("customerCategory"))) {
                updates.put("fundPurchase.rejectCode", "CUSTOMER_RESTRICTED");
                updates.put("_outputContent", Messages.get("purchase.customerRestricted", locale));
            } else if (!"valid".equals(result.getString("riskAssessmentStatus"))) {
                String statusText = Messages.get("missing".equals(result.getString("riskAssessmentStatus"))
                        ? "purchase.riskMissing" : "purchase.riskExpired", locale);
                updates.put("fundPurchase.rejectCode", "RISK_ASSESSMENT_REQUIRED");
                updates.put("_question", Messages.get("purchase.riskPrompt", locale, statusText));
            }
            log.info("[Timing] riskCheckNode took {}ms (risk={})", System.currentTimeMillis() - start,
                    result.getString("riskAssessmentStatus"));
        } else {
            updates.put("fundPurchase.riskAssessmentStatus", "missing");
            updates.put("fundPurchase.rejectCode", "RISK_ASSESSMENT_LOOKUP_FAILED");
            updates.put("_question", Messages.get("purchase.riskLookupFailed", turnLocale(state)));
            // ★ 0916：原来只打 (FAILED)，原因（errCode/errMessage）整段丢弃
            //   ⇒ 云端「风险评估状态查询失败」查了一整轮才定位到是脚本没跑起来。
            //   message 走 base64，避开 RedactingLogFilter 的「关键字 + [:|=]」DENY。
            log.warn("[Timing] riskCheckNode took {}ms (FAILED: errCode={}, errB64={})",
                    System.currentTimeMillis() - start,
                    result.getErrorCode(), SafeLogPayload.encode(result.getErrorMessage()));
        }
        return updates;
    }

    private Map<String, Object> askRiskWillingnessLogic(OverAllState state) {
        return RiskAssessmentSubgraphBuilder.onWillingnessAccepted(state);
    }

    private Map<String, Object> riskScoringNode(OverAllState state) {
        String customerId = customerIdOrFallback(state);
        Map<String, Object> result = RiskAssessmentSubgraphBuilder.scoreRisk(state, scriptExecutor, SCRIPT, customerId);
        result.put("_question", "");  // 清空风险评估问题文本（用空字符串而非 null，避免 ConcurrentHashMap 问题）
        return result;
    }

    private Map<String, Object> declineNodeLogic(OverAllState state) {
        Map<String, Object> result = new HashMap<>();
        result.put("_outputContent", Messages.get("purchase.riskDeclined", turnLocale(state)));
        result.put("_outputType", "TEXT");
        result.put("_isFinal", true);
        result.put("_summaryContent", "WEALTH_PURCHASE: declined risk assessment");
        return result;
    }

    // ==================== 确定性管道：基金解析 ====================

    private Map<String, Object> resolveFundNode(OverAllState state) {
        long start = System.currentTimeMillis();
        String fundName = getStringValue(state, "fundPurchase.fundName");
        String explicitCode = firstNonBlank(
                getStringValue(state, "fundPurchase.fundCode"),
                getStringValue(state, "turn.productCode"),
                com.mobileagent.app.i18n.TurnContext.productCode());
        String customerId = customerIdOrFallback(state);
        String locale = turnLocale(state);
        Map<String, Object> updates = new HashMap<>();
        updates.put("fundPurchase.unsupportedProduct", false);

        // 展示款（HTF）只是展示身份，不对应任何具体可申购 SKU。
        // 这里必须先短路，否则 Python 名称模糊匹配会把它漂移成 519066 / HTF-WJ / HTF-JX 等别的基金。
        String rawQuery = explicitCode != null && !explicitCode.isBlank() ? explicitCode : fundName;
        var queryProduct = com.mobileagent.app.mock.ProductCatalog.find(rawQuery).orElse(null);
        if (queryProduct != null
                && com.mobileagent.app.mock.ProductCatalog.capabilityOf(queryProduct)
                        == com.mobileagent.app.mock.ProductCatalog.PurchaseCapability.NEED_CHOICE) {
            updates.put("fundPurchase.unsupportedProduct", true);
            updates.put("fundPurchase.rejectCode", "NEED_CHOICE");
            updates.put("_question", "");
            updates.put("_outputContent", Messages.get("purchase.fundNeedsSelection", locale,
                    ProductView.customerName(queryProduct.name(), locale)));
            updates.put("_outputType", "TEXT");
            updates.put("_summaryContent", "WEALTH_PURCHASE: display entry needs selection (" + queryProduct.code() + ")");
            log.info("[Timing] resolveFundNode took {}ms (NEED_CHOICE {})", System.currentTimeMillis() - start, queryProduct.code());
            return updates;
        }

        ScriptExecutor.ScriptResult result = scriptExecutor.execute(SCRIPT,
                "--action", "resolve_fund", "--customer-id", customerId,
                "--fund-code", explicitCode != null ? explicitCode : "",
                "--fund-name", fundName != null ? fundName : "");
        if (result.isSuccess()) {
            updates.putAll(filterNonNull(result.getStateUpdates()));
            String fundType = result.getString("fundType");
            int matches = result.getInt("matches", 0);
            if (matches == 1 && fundType != null && !"PUBLIC".equals(fundType)) {
                String displayName = result.getString("fundName") + "（" + result.getString("fundCode") + "）";
                updates.put("fundPurchase.unsupportedProduct", true);
                updates.put("fundPurchase.rejectCode", "NOT_SUPPORTED_ONLINE");
                updates.put("_question", "");
                updates.put("_outputContent", Messages.get("purchase.fundPrivateNotSupported", locale, displayName));
                updates.put("_outputType", "TEXT");
            } else if (matches > 1) {
                // 从 stateUpdates 取 JSON 字符串（Python json.dumps 生成），不要用 data.candidates.toString()（Java 格式非 JSON）
                String candidatesJson = getStringValue(state, "fundPurchase.resolveCandidates");
                if (candidatesJson == null || candidatesJson.isEmpty()) {
                    // resolveCandidates 还没写入 state，从 updates 里取
                    Object fromUpdates = updates.get("fundPurchase.resolveCandidates");
                    candidatesJson = fromUpdates != null ? fromUpdates.toString() : "[]";
                }
                // 名称歧义不得静默挑一只：多候选统一走 NEED_CHOICE 清单，等待用户选择。
                updates.put("fundPurchase.rejectCode", "NEED_CHOICE");
                updates.put("_question", formatFundChoiceQuestion(candidatesJson, turnLocale(state)));
            } else if (matches == 0) {
                // 目录已知但不在购买表的产品不能一律当"名字打错"，也不能一律说"不支持在线购买"：
                // 按能力拆成 仅展示 / 不支持在线购买 / 停售 / 需进一步选择 / 暂不可申购，各自独立状态与原因码。
                if (queryProduct != null) {
                    updates.put("fundPurchase.unsupportedProduct", true);
                    updates.put("_question", "");
                    var capability = com.mobileagent.app.mock.ProductCatalog.capabilityOf(queryProduct);
                    String shownName = ProductView.customerName(queryProduct.name(), locale);
                    String message;
                    String rejectCode;
                    if (capability == com.mobileagent.app.mock.ProductCatalog.PurchaseCapability.OFF_SALE) {
                        message = Messages.get("purchase.fundSuspended", locale, shownName);
                        rejectCode = "OFF_SALE";
                    } else if (capability == com.mobileagent.app.mock.ProductCatalog.PurchaseCapability.DISPLAY_ONLY) {
                        message = Messages.get("purchase.fundNotPurchasable", locale, shownName,
                                com.mobileagent.app.i18n.DisplayPhrases.type(queryProduct.type(), locale));
                        rejectCode = "DISPLAY_ONLY";
                    } else if (capability == com.mobileagent.app.mock.ProductCatalog.PurchaseCapability.NEED_CHOICE) {
                        message = Messages.get("purchase.fundNeedsSelection", locale, shownName);
                        rejectCode = "NEED_CHOICE";
                    } else if (capability == com.mobileagent.app.mock.ProductCatalog.PurchaseCapability.NOT_SUPPORTED_ONLINE) {
                        message = Messages.get("purchase.fundChannelUnsupported", locale, shownName);
                        rejectCode = "NOT_SUPPORTED_ONLINE";
                    } else {
                        // 目录标注可在线购买、购买表却查不到 —— 两源接缝，按"暂不可申购"如实提示并留日志。
                        message = Messages.get("purchase.fundUnavailable", locale, shownName);
                        rejectCode = "CATALOG_ONLINE_MISSING";
                        log.warn("[WealthPurchase] catalog says ONLINE but purchase table missing: code={}", queryProduct.code());
                    }
                    updates.put("fundPurchase.rejectCode", rejectCode);
                    updates.put("_outputContent", message);
                    updates.put("_outputType", "TEXT");
                    updates.put("_summaryContent", "WEALTH_PURCHASE: not purchasable online ("
                            + queryProduct.code() + ", " + rejectCode + ")");
                } else {
                    updates.put("fundPurchase.rejectCode", "NOT_FOUND");
                    updates.put("_question", Messages.get("purchase.fundNotFound", locale,
                            fundName == null ? "" : fundName));
                }
            }
        } else {
            updates.put("fundPurchase.resolveMatches", 0);
            updates.put("fundPurchase.rejectCode", "LOOKUP_FAILED");
            updates.put("_outputContent", Messages.get("purchase.fundQueryFailed", turnLocale(state)));
        }
        log.info("[Timing] resolveFundNode took {}ms", System.currentTimeMillis() - start);
        return updates;
    }

    private Map<String, Object> askFundChoiceLogic(OverAllState state) {
        String userInput = getLatestInput(state);
        Map<String, Object> result = new HashMap<>();
        result.put("_question", "");
        result.put("_latestUserInput", "");
        if (userInput != null && !userInput.isEmpty()) {
            String candidates = getStringValue(state, "fundPurchase.resolveCandidates");
            String[] matched = matchFundFromCandidates(userInput, candidates);
            if (matched != null) {
                result.put("fundPurchase.fundCode", matched[0]);
                result.put("fundPurchase.fundName", matched[1]);
            } else {
                String fundName = rejectGenericFundName(userInput);
                if (fundName != null) result.put("fundPurchase.fundName", fundName);
            }
        }
        return result;
    }

    private Map<String, Object> askFundNameRetryLogic(OverAllState state) {
        String userInput = getLatestInput(state);
        Map<String, Object> result = new HashMap<>();
        result.put("_question", "");
        result.put("_latestUserInput", "");
        if (userInput != null && !userInput.isEmpty()) {
            String fundName = rejectGenericFundName(userInput);
            if (fundName != null) result.put("fundPurchase.fundName", fundName);
        }
        return result;
    }

    // ==================== 确定性管道：准入评估 ====================

    private Map<String, Object> batchEligibilityNode(OverAllState state) {
        long start = System.currentTimeMillis();
        String fundCode = getStringValue(state, "fundPurchase.fundCode");
        String fundName = getStringValue(state, "fundPurchase.fundName");
        String customerId = customerIdOrFallback(state);
        ScriptExecutor.ScriptResult result = scriptExecutor.execute(SCRIPT,
                "--action", "eligibility_batch", "--customer-id", customerId,
                "--fund-code", fundCode != null ? fundCode : "");
        Map<String, Object> updates = new HashMap<>();
        if (result.isSuccess()) {
            updates.putAll(filterNonNull(result.getStateUpdates()));
            String displayName = (fundName != null ? fundName : "") + "（" + (fundCode != null ? fundCode : "") + "）";
            String locale = turnLocale(state);
            if (!result.getBool("isOnSale")) {
                updates.put("fundPurchase.rejectCode", "OFF_SALE");
                updates.put("_outputContent", Messages.get("purchase.fundNotOnSale", locale, displayName,
                        salesStatusText(result.getString("salesStatus"), locale)));
            } else if (!"matched".equals(result.getString("suitabilityResult"))) {
                String suit = result.getString("suitabilityResult");
                String fundLevel = result.getString("fundLevel");
                updates.put("fundPurchase.rejectCode", "mismatched".equals(suit) ? "SUITABILITY_MISMATCH" : "SUITABILITY_UNKNOWN");
                updates.put("_outputContent", "mismatched".equals(suit)
                        ? Messages.get("purchase.suitabilityMismatch", locale, displayName,
                                fundLevel != null ? fundLevel : "—")
                        : Messages.get("purchase.suitabilityUnavailable", locale));
            } else if (purchaseFunnel != null) {
                String flowId = purchaseFunnel.started(getStringValue(state, "_sessionId"),
                        getStringValue(state, "turn.id"), fundCode);
                if (flowId != null) {
                    updates.put("fundPurchase.trustedFlowId", flowId);
                }
            }
        } else {
            updates.put("_outputContent", Messages.get("purchase.eligibilityFailed", turnLocale(state)));
        }
        log.info("[Timing] batchEligibilityNode took {}ms (suit={})", System.currentTimeMillis() - start,
                result.isSuccess() ? result.getString("suitabilityResult") : "ERROR");
        return updates;
    }

    // ==================== 确定性管道：交易组装 ====================

    private Map<String, Object> amountRouterNode(OverAllState state) {
        String amount = getStringValue(state, "fundPurchase.amount");
        Map<String, Object> result = new HashMap<>();
        if (amount == null || amount.isEmpty()) {
            result.put("_question", amountQuestion(getStringValue(state, "fundPurchase.minAmount"), turnLocale(state)));
        }
        return result;
    }

    static String amountQuestion(String minAmount) {
        return amountQuestion(minAmount, "zh-CN");
    }

    static String amountQuestion(String minAmount, String locale) {
        if (minAmount == null || minAmount.isBlank()) {
            return Messages.get("purchase.askAmount", locale);
        }
        try {
            String formatted = new BigDecimal(minAmount.trim()).stripTrailingZeros().toPlainString();
            return Messages.get("purchase.askAmountWithMin", locale, formatted);
        } catch (NumberFormatException ignored) {
            return Messages.get("purchase.askAmount", locale);
        }
    }

    private Map<String, Object> askAmountLogic(OverAllState state) {
        String userInput = getLatestInput(state);
        Map<String, Object> result = new HashMap<>();
        result.put("_question", "");
        result.put("_latestUserInput", "");
        if (userInput != null && !userInput.isEmpty()) {
            String cleaned = userInput.replaceAll("[^0-9.]", "");
            if (!cleaned.isEmpty()) {
                result.put("fundPurchase.amount", cleaned);
            } else {
                try {
                    Map<String, Object> extracted = callExtractModel(userInput);
                    Object amt = extracted.get("fundPurchase.amount");
                    if (amt != null) result.put("fundPurchase.amount", amt);
                } catch (Exception ignored) {}
            }
        }
        return result;
    }

    private Map<String, Object> listAccountsNode(OverAllState state) {
        long start = System.currentTimeMillis();
        String customerId = customerIdOrFallback(state);
        ScriptExecutor.ScriptResult result = scriptExecutor.execute(SCRIPT,
                "--action", "list_accounts", "--customer-id", customerId);
        Map<String, Object> updates = new HashMap<>();
        if (result.isSuccess()) {
            updates.putAll(filterNonNull(result.getStateUpdates()));
            int count = result.getInt("count", 0);
            if (count == 0) {
                updates.put("_outputContent", Messages.get("purchase.noAccount", turnLocale(state)));
            } else if (count > 1) {
                // 从 stateUpdates 取 Python 脚本写的 JSON 字符串（不是 data 的 Java toString）
                Object accountsJson = result.getStateUpdates().get("fundPurchase.availableAccounts");
                String accounts = accountsJson != null ? accountsJson.toString() : null;
                if (accounts == null || accounts.isEmpty()) {
                    // fallback: 从 data 构造 JSON
                    accounts = result.getData().get("accounts") != null
                            ? result.getData().get("accounts").toString() : "[]";
                }
                updates.put("_question", formatAccountChoiceQuestion(accounts, turnLocale(state)));
            }
        }
        log.info("[Timing] listAccountsNode took {}ms", System.currentTimeMillis() - start);
        return updates;
    }

    private Map<String, Object> askDebitAccountLogic(OverAllState state) {
        String userInput = getLatestInput(state);
        Map<String, Object> result = new HashMap<>();
        result.put("_question", "");
        result.put("_latestUserInput", "");
        if (userInput != null && !userInput.isEmpty()) {
            String accounts = getStringValue(state, "fundPurchase.availableAccounts");
            String[] matched = matchAccountFromList(userInput, accounts);
            if (matched != null) {
                result.put("fundPurchase.accountId", matched[0]);
                result.put("fundPurchase.accountLabel", matched[1]);
            }
        }
        return result;
    }

    private Map<String, Object> batchAssemblyNode(OverAllState state) {
        long start = System.currentTimeMillis();
        String fundCode = getStringValue(state, "fundPurchase.fundCode");
        String amount = getStringValue(state, "fundPurchase.amount");
        String accountId = getStringValue(state, "fundPurchase.accountId");
        String customerId = customerIdOrFallback(state);
        // 单账户自动选中
        if (accountId == null || accountId.isEmpty()) {
            String accounts = getStringValue(state, "fundPurchase.availableAccounts");
            String[] matched = matchAccountFromList(null, accounts);
            if (matched != null) {
                accountId = matched[0];
            }
        }
        String minAmount = getStringValue(state, "fundPurchase.minAmount");
        // 低于起购价作为独立状态：先给本地化、可读的明确提示，不让它退化成一串中文原因。
        if (fundCode != null && !fundCode.isEmpty() && amount != null && !amount.isEmpty()
                && minAmount != null && !minAmount.isEmpty()) {
            try {
                java.math.BigDecimal amt = new java.math.BigDecimal(amount.replace("元", "").trim());
                java.math.BigDecimal min = new java.math.BigDecimal(minAmount.trim());
                if (amt.compareTo(min) < 0) {
                    Map<String, Object> belowMin = new HashMap<>();
                    belowMin.put("fundPurchase.rejectCode", "BELOW_MIN");
                    belowMin.put("_question", Messages.get("purchase.amountBelowMinimum", turnLocale(state),
                            amt.stripTrailingZeros().toPlainString(), min.stripTrailingZeros().toPlainString()));
                    return belowMin;
                }
            } catch (NumberFormatException ignored) {
                // 非数字金额交给 Python 校验统一给出原因
            }
        }
        ScriptExecutor.ScriptResult result = scriptExecutor.execute(SCRIPT,
                "--action", "assembly_build", "--customer-id", customerId,
                "--fund-code", fundCode != null ? fundCode : "",
                "--amount", amount != null ? amount : "",
                "--account-id", accountId != null ? accountId : "");
        Map<String, Object> updates = new HashMap<>();
        if (result.isSuccess()) {
            updates.putAll(filterNonNull(result.getStateUpdates()));
            if (!result.getBool("passed")) {
                String reasons = result.getData().get("reasons") != null
                        ? result.getData().get("reasons").toString() : "验证失败";
                String locale = turnLocale(state);
                // 英文轮不得直接拼接 Python 的中文原因；用本地化的通用规则说明。
                String shownReason = com.mobileagent.app.i18n.AppLocale.isEnglish(locale)
                        ? Messages.get("purchase.amountRuleViolation", locale)
                        : reasons;
                updates.put("fundPurchase.rejectCode", "AMOUNT_RULE_VIOLATION");
                updates.put("_question", Messages.get("purchase.askAmountInvalid", locale, shownReason));
            } else {
                if (accountId != null && !accountId.isBlank()) {
                    updates.put("fundPurchase.accountId", accountId);
                }
                String mode = result.getString("mode");
                if (mode != null && !"transaction_enabled".equals(mode)) {
                    updates.put("_outputContent", Messages.get("purchase.previewOnly", turnLocale(state)));
                }
            }
        } else {
            updates.put("_outputContent", Messages.get("purchase.assemblyFailed", turnLocale(state)));
            log.warn("[WealthPurchase] assembly_build failed errorCode={} message={}",
                    result.getErrorCode(), result.getErrorMessage());
        }
        log.info("[Timing] batchAssemblyNode took {}ms (passed={})", System.currentTimeMillis() - start,
                result.isSuccess() ? result.getBool("passed") : "ERROR");
        return updates;
    }

    private Map<String, Object> askAmountRetryLogic(OverAllState state) {
        return askAmountLogic(state);
    }

    // ==================== confirmation ReactAgent ====================

    private Map<String, Object> prepareConfirmationInputNode(OverAllState state) {
        return Map.of(
                "messages", List.of(new UserMessage(confirmationPreviewInput(state))),
                CONFIRMATION_METHOD, "",
                CONFIRMATION_REQUESTED, false,
                CONFIRMED, false,
                CONFIRMATION_ID, "");
    }

    private String confirmationPreviewInput(OverAllState state) {
        return confirmationInjectedInput(
                getStringValue(state, "fundPurchase.previewRef"),
                getStringValue(state, "fundPurchase.previewContent"),
                getStringValue(state, "fundPurchase.fundName"),
                getStringValue(state, "fundPurchase.amount"),
                confirmationAccountLabel(state),
                turnLocale(state));
    }

    /** 确认代理注入内容；英文轮输出英文键与英文骨架，中文分支保持原文。 */
    static String confirmationInjectedInput(String previewRef, String previewContent, String fundName,
                                            String amount, String accountLabel, String locale) {
        if (com.mobileagent.app.i18n.AppLocale.isEnglish(locale)) {
            return String.format(
                    "previewRef: %s\npreviewContent: %s\n\n"
                            + "=== Customer must repeat the following three elements (values must match exactly) ===\n"
                            + "Fund name: %s\nAmount: %s\nDebit account: %s\n=== End of three elements ===\n\n"
                            + "Show the preview to the customer and obtain exact confirmation.\n"
                            + "When the customer repeats the three elements, every value must match the preview exactly. "
                            + "If the amount differs (for example the preview says 30000 but the customer says 3000), "
                            + "it is not a match and you must ask the customer to repeat.",
                    previewRef != null ? previewRef : "",
                    previewContent != null ? projectPurchasePreview(previewContent) : "",
                    fundName != null ? ProductView.customerName(fundName, locale) : "",
                    amount != null ? customerAmount(amount, locale) : "",
                    accountLabel != null ? customerAccount(accountLabel, locale) : "");
        }
        return String.format(
                "previewRef: %s\npreviewContent: %s\n\n=== 客户必须复述以下三要素（值必须完全匹配）===\n"
                        + "基金名称: %s\n购买金额: %s 元\n扣款账户: %s\n=== 三要素结束 ===\n\n"
                        + "请向客户展示预览并获取精准确认。\n"
                        + "客户复述时，三个值必须与上面的完全匹配。金额数值不一致（如预览30000但客户说3000）则不匹配，必须要求重新复述。",
                previewRef != null ? previewRef : "",
                previewContent != null ? previewContent : "",
                fundName != null ? fundName : "",
                amount != null ? amount : "",
                accountLabel != null ? accountLabel : "");
    }

    private Map<String, Object> askFromQuestionLogic(OverAllState state) {
        Map<?, ?> carriedReply = state.value(GraphExecutionEngine.ORCHESTRATED_PURCHASE_REPLY).orElse(null)
                instanceof Map<?, ?> reply ? reply : Map.of();
        boolean explicitReplyRequired = !carriedReply.isEmpty();
        String userInput = getLatestInput(state);
        if (explicitReplyRequired) {
            String turnId = state.value("turn.id", "");
            userInput = !turnId.isBlank() && turnId.equals(carriedReply.get("turnId"))
                    && carriedReply.get("text") instanceof String text
                    ? text : "";
            log.info("[WealthPurchaseGraph] Orchestrated confirmation uses current-turn reply: available={}",
                    !userInput.isBlank());
        }
        String question = getStringValue(state, "_question");
        boolean previewBound = hasConfirmationBinding(state);
        String method = confirmationMethod(state, question, userInput, previewBound);
        if (explicitReplyRequired && "REVIEW".equals(method)) {
            method = "RETRY";
        }
        log.info("[WealthPurchaseGraph] Confirmation reply: path={}, previewBound={}, questionPresent={}",
                method, previewBound, question != null && !question.isBlank());
        Map<String, Object> result = new HashMap<>();
        result.put(GraphExecutionEngine.ORCHESTRATED_PURCHASE_REPLY, Map.of());
        result.put(CONFIRMATION_METHOD, method);
        result.put(CONFIRMATION_REQUESTED, false);
        result.put(CONFIRMED, false);
        result.put(CONFIRMATION_ID, "");
        result.put("_question", "");
        result.put("_latestUserInput", "");
        if ("REVIEW".equals(method)) {
            boolean english = AppLocale.isEnglish(turnLocale(state));
            result.put("messages", List.of(new UserMessage(
                    confirmationPreviewInput(state) + resumeBlock(question, userInput, english))));
        }
        return result;
    }

    private String confirmationMethod(OverAllState state, String question, String reply, boolean previewBound) {
        if (reply == null || reply.isBlank()) {
            return "RETRY";
        }
        String input = reply.strip();
        String normalized = input.replaceFirst("[。！!.]+$", "").strip().toLowerCase(Locale.ROOT);
        if (getCancelKeywords().contains(normalized) || "cancel".equals(normalized)) {
            return "CANCEL";
        }
        if (question == null || question.isBlank() || !previewBound
                || SIMPLE_CONSENT.contains(normalized)) {
            return "RETRY";
        }
        var fields = STRUCTURED_CONFIRMATION.matcher(input);
        String name = getStringValue(state, "fundPurchase.fundName");
        String cardFund = SHARED_CARD_FUND_DECORATION.matcher(name).replaceAll("");
        var card = SHARED_CARD_CONFIRMATION.matcher(input);
        if (card.matches()) {
            return card.group("fund").equals(cardFund)
                    && matchesConfirmationAmount(state, card.group("amount"))
                    && matchesOwnedAccountLastFour(state, card.group("last4")) ? "EXACT" : "RETRY";
        }
        if (!fields.matches()) {
            if (STRUCTURED_CONFIRMATION_START.matcher(input).find()
                    || SHARED_CARD_FRAGMENT.matcher(input).find()
                    || input.equals(cardFund)) {
                return "RETRY";
            }
            return "REVIEW";
        }
        String fund = fields.group("fund").strip();
        String code = getStringValue(state, "fundPurchase.fundCode");
        String account = confirmationAccountLabel(state);
        return (fund.equals(name) || fund.equals(code) || fund.equals(name + " (" + code + ")"))
                && normalizeAccountLabel(fields.group("account")).equals(normalizeAccountLabel(account))
                && matchesConfirmationAmount(state, fields.group("amount").replace(",", ""))
                ? "EXACT" : "RETRY";
    }

    private boolean matchesConfirmationAmount(OverAllState state, String amount) {
        return new BigDecimal(amount).compareTo(new BigDecimal(getStringValue(state, "fundPurchase.amount"))) == 0;
    }

    private boolean matchesOwnedAccountLastFour(OverAllState state, String lastFour) {
        var previewAccount = PREVIEW_LAST_FOUR.matcher(confirmationAccountLabel(state));
        if (!previewAccount.matches() || !lastFour.equals(previewAccount.group(1))) {
            return false;
        }
        String selectedAccount = getStringValue(state, "fundPurchase.accountId");
        try {
            var accounts = objectMapper.readTree(state.value("fundPurchase.availableAccounts", "[]"));
            if (accounts == null || !accounts.isArray()) {
                return false;
            }
            boolean matched = false;
            for (var account : accounts) {
                if (lastFour.equals(account.path("last4").textValue())) {
                    if (matched || !selectedAccount.equals(account.path("accountId").textValue())) {
                        return false;
                    }
                    matched = true;
                }
            }
            return matched;
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            return false;
        }
    }

    private static String normalizeAccountLabel(String label) {
        return ACCOUNT_LABEL_SPACING.matcher(label.strip()).replaceFirst("尾号");
    }

    private String confirmationAccountLabel(OverAllState state) {
        var field = PREVIEW_ACCOUNT.matcher(state.value("fundPurchase.previewContent", ""));
        if (!field.find()) {
            return "";
        }
        String label = field.group("label").strip();
        return field.find() ? "" : label;
    }

    private boolean hasConfirmationBinding(OverAllState state) {
        String accountId = getStringValue(state, "fundPurchase.accountId");
        String amount = getStringValue(state, "fundPurchase.amount");
        return "transaction_enabled".equals(getStringValue(state, "fundPurchase.mode"))
                && Boolean.TRUE.equals(state.value("fundPurchase.validated").orElse(false))
                && accountId != null && !accountId.isBlank()
                && accountId.equals(getStringValue(state, "fundPurchase.debitAccount"))
                && amount != null && amount.matches("[0-9]+(?:\\.[0-9]+)?")
                && new BigDecimal(amount).signum() > 0
                && !confirmationAccountLabel(state).isBlank()
                && List.of("previewRef", "fundName", "fundCode").stream()
                        .map(field -> getStringValue(state, "fundPurchase." + field))
                        .allMatch(value -> value != null && !value.isBlank());
    }

    private Map<String, Object> verifyConfirmationNode(OverAllState state) {
        String method = state.value(CONFIRMATION_METHOD, "");
        boolean reviewRequested = "REVIEW".equals(method)
                && Boolean.TRUE.equals(state.value(CONFIRMATION_REQUESTED).orElse(false))
                && state.value("_question", "").isBlank();
        if ((!reviewRequested && !"EXACT".equals(method)) || !hasConfirmationBinding(state)) {
            return Map.of(CONFIRMED, false);
        }
        String[] args = {"--action", "verify_confirm", "--customer-id", customerIdOrFallback(state),
                "--confirmed", "true"};
        ScriptExecutor.ScriptResult result = reviewRequested && toolMetrics != null
                ? scriptExecutor.execute(SCRIPT,
                        () -> toolMetrics.recordTerminal(
                                com.mobileagent.app.observability.SpringToolExecutionMetrics.Tool.STATEFUL_SCRIPT), args)
                : scriptExecutor.execute(SCRIPT, args);
        String confirmationId = result.getString("confirmationId");
        if (!result.isSuccess() || !result.getBool("confirmed")
                || confirmationId == null || confirmationId.isBlank()) {
            log.warn("[WealthPurchaseGraph] Confirmation verification did not succeed: errorCode={}",
                    result.getErrorCode());
            return Map.of(CONFIRMED, false);
        }
        return Map.of(CONFIRMED, true, CONFIRMATION_ID, confirmationId);
    }

    // Retain the deployed skill's tool contract while only accepting a request for this graph's verification.
    static final class ConfirmationRequestTool implements StateAwareToolCallback {
        private static final Pattern VERIFY_COMMAND = Pattern.compile(
                "(?:python|python3)\\h+" + Pattern.quote(SCRIPT)
                        + "\\h+--action\\h+verify_confirm\\h+--customer-id\\h+\\S+\\h+--confirmed\\h+true");
        private static final ToolDefinition DEFINITION = DefaultToolDefinition.builder()
                .name("execute_script_stateful")
                .description("Request verify_confirm for the pending purchase only. "
                        + "Do this only when the latest customer reply matches the fund, amount and debit account.")
                .inputSchema("""
                        {"type":"object","properties":{"command":{"type":"string"}},
                         "required":["command"],"additionalProperties":false}
                        """)
                .build();
        private final ObjectMapper objectMapper;

        ConfirmationRequestTool(ObjectMapper objectMapper) {
            this.objectMapper = objectMapper;
        }

        @Override
        public ToolDefinition getToolDefinition() {
            return DEFINITION;
        }

        @Override
        public String call(String input) {
            return call(input, null);
        }

        @Override
        public String call(String input, ToolContext context) {
            Map<String, Object> updates = context == null ? null
                    : ToolContextHelper.getStateForUpdate(context).orElse(null);
            if (updates == null) {
                return "Confirmation context is unavailable.";
            }
            if (isVerificationRequest(input)) {
                updates.put(CONFIRMATION_REQUESTED, true);
                return "Confirmation verification requested.";
            }
            log.warn("[WealthPurchaseGraph] Rejected out-of-scope confirmation tool request");
            updates.put(CONFIRMATION_METHOD, "RETRY");
            updates.put("_question", confirmationQuestion(null, com.mobileagent.app.i18n.TurnContext.locale()));
            return "Only verify_confirm is available. Wait for the customer's reply.";
        }

        private boolean isVerificationRequest(String input) {
            if (input == null) {
                return false;
            }
            try {
                String command = input.strip();
                if (command.startsWith("{")) {
                    command = objectMapper.readTree(command).path("command").asText();
                }
                return VERIFY_COMMAND.matcher(command.strip()).matches();
            } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                return false;
            }
        }
    }

    /** 续答上下文块；包级可见供定向单测，中文分支逐字保留 */
    static String resumeBlock(String question, String userInput, boolean english) {
        if (english) {
            return "\n---\nLatest answer:\n"
                + (question != null && !question.isEmpty()
                    ? "  Question: " + question + "\n  Answer: " + userInput
                    : "  Customer input: " + userInput);
        }
        return "\n---\n最新回答：\n"
            + (question != null && !question.isEmpty()
                ? "  问题：" + question + "\n  回答：" + userInput
                : "  客户输入：" + userInput);
    }

    // ==================== 确定性安全节点 ====================

    private Map<String, Object> authNode(OverAllState state) {
        long start = System.currentTimeMillis();
        String customerId = customerIdOrFallback(state);
        ScriptExecutor.ScriptResult authResult = scriptExecutor.execute(SCRIPT,
                "--action", "perform_auth", "--customer-id", customerId);
        Map<String, Object> result = new HashMap<>();
        if (!authResult.isSuccess() || !"SUCCESS".equals(authResult.getString("authStatus"))) {
            result.put("_outputContent", Messages.get("purchase.authFailed", turnLocale(state)));
            result.put("fundPurchase.rejectCode", "AUTH_FAILED");
            result.put("_isFinal", true);
            log.info("[Timing] authNode took {}ms (FAILED)", System.currentTimeMillis() - start);
            return result;
        }
        result.put("fundPurchase.authId", authResult.getString("authId"));
        result.put("fundPurchase.authStatus", "SUCCESS");
        result.putAll(authResult.getStateUpdates());
        log.info("[Timing] authNode took {}ms (OK)", System.currentTimeMillis() - start);
        return result;
    }

    private Map<String, Object> submitNode(OverAllState state) {
        long start = System.currentTimeMillis();
        String customerId = customerIdOrFallback(state);
        String previewRef = getStringValue(state, "fundPurchase.previewRef");
        String authId = getStringValue(state, "fundPurchase.authId");
        String fundCode = getStringValue(state, "fundPurchase.fundCode");
        Map<String, Object> result = new HashMap<>();
        // 幂等守卫
        if (previewRef != null && submittedPreviewRefs.contains(previewRef)) {
            result.put("_outputContent", Messages.get("purchase.duplicatePreview", turnLocale(state)));
            result.put("fundPurchase.rejectCode", "DUPLICATE_PREVIEW");
            result.put("_isFinal", true);
            return result;
        }
        // 前置重验
        if (fundCode != null) {
            ScriptExecutor.ScriptResult saleCheck = scriptExecutor.execute(SCRIPT,
                    "--action", "get_sale_facts", "--customer-id", customerId, "--fund-code", fundCode);
            if (!saleCheck.isSuccess() || !saleCheck.getBool("isOnSale")) {
                result.put("_outputContent", Messages.get("purchase.noLongerPurchasable", turnLocale(state)));
                result.put("fundPurchase.rejectCode", "NO_LONGER_ON_SALE");
                result.put("_isFinal", true);
                log.warn("[Timing] submitNode took {}ms (FUND_NOT_ON_SALE)", System.currentTimeMillis() - start);
                return result;
            }
        }
        String debitAccount = getStringValue(state, "fundPurchase.debitAccount");
        if (debitAccount == null || debitAccount.isBlank()
                || !debitAccount.equals(getStringValue(state, "fundPurchase.accountId"))
                || previewRef == null || previewRef.isBlank() || authId == null || authId.isBlank()) {
            result.put("_outputContent", Messages.get("purchase.orderSubmitFailed", turnLocale(state)));
            result.put("fundPurchase.rejectCode", "ORDER_SUBMIT_FAILED");
            result.put("_isFinal", true);
            return result;
        }
        if (!submittedPreviewRefs.add(previewRef)) {
            result.put("_outputContent", Messages.get("purchase.duplicatePreview", turnLocale(state)));
            result.put("fundPurchase.rejectCode", "DUPLICATE_PREVIEW");
            result.put("_isFinal", true);
            return result;
        }
        ScriptExecutor.ScriptResult submitResult = scriptExecutor.execute(SCRIPT,
                "--action", "submit", "--customer-id", customerId,
                "--confirmation-id", previewRef, "--auth-id", authId,
                "--account-id", debitAccount, "--idempotency-key", previewRef);
        String orderId = submitResult.getString("orderId");
        if (!submitResult.isSuccess() || orderId == null || orderId.isBlank()
                || !"ACCEPTED".equals(submitResult.getString("orderStatus"))
                || !debitAccount.equals(submitResult.getString("accountId"))) {
            String code = submitResult.getErrorCode();
            if ("SUBMIT_BINDING_INVALID".equals(code) || "SUBMIT_ACCOUNT_UNAVAILABLE".equals(code)) {
                submittedPreviewRefs.remove(previewRef);
            }
            result.put("_outputContent", Messages.get("purchase.orderSubmitFailed", turnLocale(state)));
            result.put("fundPurchase.rejectCode", "ORDER_SUBMIT_FAILED");
            result.put("_isFinal", true);
            log.warn("[Timing] submitNode took {}ms (FAILED)", System.currentTimeMillis() - start);
            return result;
        }
        if (purchaseFunnel != null) {
            purchaseFunnel.accepted(getStringValue(state, "_sessionId"), getStringValue(state, "turn.id"),
                    fundCode, getStringValue(state, "fundPurchase.trustedFlowId"), orderId);
        }
        result.put("fundPurchase.orderId", orderId);
        result.putAll(submitResult.getStateUpdates());
        log.info("[Timing] submitNode took {}ms (OK)", System.currentTimeMillis() - start);
        return result;
    }

    private Map<String, Object> getOrderStatusNode(OverAllState state) {
        long start = System.currentTimeMillis();
        String customerId = customerIdOrFallback(state);
        String orderId = getStringValue(state, "fundPurchase.orderId");
        ScriptExecutor.ScriptResult result = scriptExecutor.execute(SCRIPT,
                "--action", "get_order_status", "--customer-id", customerId,
                "--order-id", orderId != null ? orderId : "");
        Map<String, Object> updates = new HashMap<>();
        if (result.isSuccess()) {
            updates.put("fundPurchase.orderStatus", result.getString("status"));
        }
        log.info("[Timing] getOrderStatusNode took {}ms", System.currentTimeMillis() - start);
        return updates;
    }

    // ==================== 结果格式化 ====================

    private Map<String, Object> formatResultNode(OverAllState state) {
        String orderStatus = getStringValue(state, "fundPurchase.orderStatus");
        String fundName = getStringValue(state, "fundPurchase.fundName");
        String amount = getStringValue(state, "fundPurchase.amount");
        String orderId = getStringValue(state, "fundPurchase.orderId");
        String accountLabel = getStringValue(state, "fundPurchase.accountLabel");
        String fee = getStringValue(state, "fundPurchase.subscriptionFee");
        String feeRate = getStringValue(state, "fundPurchase.subscriptionRate");

        // 确认/提交阶段失败时不得生成成功回执：没有订单号，或状态不是受理/处理中，一律输出“未完成”。
        boolean accepted = "ACCEPTED".equals(orderStatus);
        boolean processing = "PROCESSING".equals(orderStatus);
        if (orderId == null || orderId.isBlank() || (!accepted && !processing)) {
            String message = Messages.get("purchase.notCompleted", turnLocale(state));
            Map<String, Object> noReceipt = new HashMap<>();
            noReceipt.put("_outputContent", message);
            noReceipt.put("_outputType", "TEXT");
            noReceipt.put("_isFinal", true);
            noReceipt.put("streaming_output", purchaseTextFlux(message));
            noReceipt.put("_summaryContent", "WEALTH_PURCHASE: NOT_COMPLETED orderId="
                    + (orderId != null ? orderId : "?") + " status=" + (orderStatus != null ? orderStatus : "?"));
            log.warn("[WealthPurchase] no success receipt: orderId={} status={}", orderId, orderStatus);
            return noReceipt;
        }

        Map<String, Object> result = purchaseReceipt(
                orderStatus, fundName, amount, orderId, accountLabel, fee, feeRate, turnLocale(state));
        return result;
    }

    /** 销售状态文本本地化：Python 返回中文状态；英文轮只做已知枚举映射，未知保留原值。 */
    static String salesStatusText(String status, String locale) {
        if (status == null || status.isBlank()) {
            return com.mobileagent.app.i18n.AppLocale.isEnglish(locale) ? "suspended" : "暂停申购";
        }
        if (com.mobileagent.app.i18n.AppLocale.isEnglish(locale)) {
            if (status.contains("暂停") || status.contains("停售")) return "suspended";
            if (status.contains("正常")) return "available for subscription";
        }
        return status;
    }

    /**
     * 购买回执：必须同时给 {@code streaming_output} 与 {@code _outputContent}，
     * 否则流式 COMPLETE 不带正文，SSE 客户端收到空回复。
     */
    static Map<String, Object> purchaseReceipt(
            String orderStatus,
            String fundName,
            String amount,
            String orderId,
            String accountLabel,
            String fee,
            String feeRate) {
        return purchaseReceipt(orderStatus, fundName, amount, orderId, accountLabel, fee, feeRate, "zh-CN");
    }

    static Map<String, Object> purchaseReceipt(
            String orderStatus,
            String fundName,
            String amount,
            String orderId,
            String accountLabel,
            String fee,
            String feeRate,
            String locale) {
        boolean english = com.mobileagent.app.i18n.AppLocale.isEnglish(locale);
        boolean accepted = "ACCEPTED".equals(orderStatus);
        String shownName = ProductView.customerName(fundName, locale);
        String shownAccount = customerAccount(accountLabel, locale);
        String shownAmount = customerAmount(amount, locale);
        String shownFee = customerAmount(fee, locale);
        StringBuilder sb = new StringBuilder();
        if (english) {
            if (accepted) sb.append("Your fund purchase request has been accepted.\n\n");
            else if ("PROCESSING".equals(orderStatus)) sb.append("Your fund purchase is being processed.\n\n");
            else if ("FAILED".equals(orderStatus)) sb.append("Your fund purchase was not completed.\n\n");
            else sb.append("The purchase flow has finished.\n\n");
            sb.append("Fund: ").append(shownName != null ? shownName : "—").append('\n');
            sb.append("Amount: ").append(shownAmount != null ? shownAmount : "—").append('\n');
            if (shownAccount != null) sb.append("Debit account: ").append(shownAccount).append('\n');
            if (feeRate != null) sb.append("Subscription fee rate: ").append(formatPercent(feeRate)).append('\n');
            if (shownFee != null) sb.append("Subscription fee: ").append(shownFee).append('\n');
            sb.append("Order ID: ").append(orderId != null ? orderId : "—").append('\n');
            sb.append("Status: ").append(orderStatus != null ? orderStatus : "—");
            if (!accepted) {
                sb.append("\n\n").append("FAILED".equals(orderStatus)
                        ? "Contact customer service if you need help."
                        : "Do not submit again. Check the latest status in the mobile banking app.");
            }
        } else {
            if (accepted) sb.append("您的基金购买申请已受理。\n\n");
            else if ("PROCESSING".equals(orderStatus)) sb.append("您的基金购买正在处理中。\n\n");
            else if ("FAILED".equals(orderStatus)) sb.append("您的基金购买未成功。\n\n");
            else sb.append("购买流程已完成。\n\n");
            sb.append("基金名称：").append(fundName != null ? fundName : "—").append("\n");
            sb.append("购买金额：").append(amount != null ? amount + " 元" : "—").append("\n");
            if (accountLabel != null) sb.append("扣款账户：").append(accountLabel).append("\n");
            if (feeRate != null) sb.append("申购费率：").append(formatPercent(feeRate)).append("\n");
            if (fee != null) sb.append("申购费：").append(fee).append(" 元\n");
            sb.append("订单编号：").append(orderId != null ? orderId : "—").append("\n");
            sb.append("订单状态：").append(orderStatus != null ? orderStatus : "—");
            if (!accepted) {
                sb.append("\n\n").append("FAILED".equals(orderStatus)
                        ? "如有疑问，请联系客服。"
                        : "请勿重复提交，请通过手机银行 APP 查看最新状态。");
            }
        }
        String receipt = sb.toString();
        Map<String, Object> result = new HashMap<>();
        result.put("_outputContent", receipt);
        result.put("_outputType", "TEXT");
        result.put("_isFinal", true);
        result.put("streaming_output", purchaseTextFlux(receipt));
        result.put("_summaryContent", String.format("WEALTH_PURCHASE: %s %s元 orderId=%s status=%s",
                fundName != null ? fundName : "?", amount != null ? amount : "?",
                orderId != null ? orderId : "?", orderStatus != null ? orderStatus : "?"));
        if (accepted) {
            result.put("_businessType", "WEALTH_PURCHASE");
            result.put("_businessResultCode", "ACCEPTED");
        }
        return result;
    }

    static String customerAccount(String label, String locale) {
        if (label == null || !com.mobileagent.app.i18n.AppLocale.isEnglish(locale)) return label;
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("(\\d{4})").matcher(label);
        String last4 = matcher.find() ? matcher.group(1) : "";
        if (label.contains("储蓄卡")) return "Debit card ****" + last4;
        if (label.contains("理财户")) return "Wealth account ****" + last4;
        return label;
    }

    static String customerAmount(String amount, String locale) {
        if (amount == null || !com.mobileagent.app.i18n.AppLocale.isEnglish(locale)) return amount;
        return "CNY " + amount.replace("元", "").trim();
    }

    static reactor.core.publisher.Flux<org.springframework.ai.chat.model.ChatResponse> purchaseTextFlux(String text) {
        org.springframework.ai.chat.messages.AssistantMessage message =
                new org.springframework.ai.chat.messages.AssistantMessage(text == null ? "" : text);
        return reactor.core.publisher.Flux.just(
                new org.springframework.ai.chat.model.ChatResponse(
                        java.util.List.of(new org.springframework.ai.chat.model.Generation(message))));
    }

    /**
     * 把小数形式的费率转成百分数文本：{@code 0.0012 → "0.12%"}、{@code 0.015 → "1.5%"}。
     *
     * <p>走 {@link java.math.BigDecimal} 而不是 {@code rate * 100} —— 后者是二进制浮点，
     * {@code 0.0012 * 100} 会得到 {@code 0.12000000000000001}，直接拼字符串就是脏数据。
     * {@code stripTrailingZeros()} 顺带消掉 {@code 1.50} 这种多余尾零（但要避开指数形式）。
     */
    private static String formatPercent(String rate) {
        if (rate == null || rate.isBlank()) return "—";
        try {
            String plain = new java.math.BigDecimal(rate.trim())
                    .multiply(new java.math.BigDecimal("100"))
                    .stripTrailingZeros()
                    .toPlainString();
            return plain + "%";
        } catch (NumberFormatException e) {
            // 费率不是数字（上游给了「面议」之类的文本）时原样透出，不吞掉信息
            log.warn("[WealthPurchase] 费率非数字，原样展示: {}", rate);
            return rate;
        }
    }

    static String confirmationNext(Boolean confirmed, Boolean validated) {
        return Boolean.TRUE.equals(confirmed) && Boolean.TRUE.equals(validated) ? "PASS" : "NEED_CONFIRM";
    }

    static String confirmationQuestion(String previewContent, String locale) {
        if (previewContent == null || previewContent.isBlank()) {
            return Messages.get("purchase.assemblyFailed", locale);
        }
        if (AppLocale.isEnglish(locale)) {
            return "Please confirm this purchase:\n" + projectPurchasePreview(previewContent)
                    + "\nReply with the fund name, amount, and the last four digits of the debit account.";
        }
        return "请确认以下购买信息：\n" + previewContent + "\n请复述基金名称、购买金额和扣款账户尾号。";
    }

    static String projectPurchasePreview(String preview) {
        StringBuilder sb = new StringBuilder();
        for (String line : preview.split("\n", -1)) {
            int idx = line.indexOf(':');
            if (idx < 0) idx = line.indexOf('：');
            if (idx < 0) {
                if (!line.isBlank()) sb.append(line).append('\n');
                continue;
            }
            String key = line.substring(0, idx).trim();
            String value = line.substring(idx + 1).trim();
            String englishKey = switch (key) {
                case "基金名称", "产品名称" -> "Fund";
                case "基金代码" -> "Code";
                case "风险等级" -> "Risk";
                case "购买金额" -> "Amount";
                case "扣款账户" -> "Debit account";
                case "净值" -> "NAV";
                case "预计份额" -> "Estimated units";
                default -> key;
            };
            String englishValue = switch (key) {
                case "基金名称", "产品名称" -> ProductView.customerName(value, "en-US");
                case "购买金额" -> customerAmount(value.replace("元", "").trim(), "en-US");
                case "扣款账户" -> customerAccount(value, "en-US");
                default -> value;
            };
            sb.append(englishKey).append(": ").append(englishValue).append('\n');
        }
        return sb.toString().stripTrailing();
    }

    private Map<String, Object> ensureConfirmQuestionNode(OverAllState state) {
        // The shared client reads bare fields from the bound Skill preview to build the confirmation card.
        String preview = hasConfirmationBinding(state) ? getStringValue(state, "fundPurchase.previewContent") : null;
        return Map.of("_question", confirmationQuestion(preview, turnLocale(state)));
    }

    private Map<String, Object> failNodeLogic(OverAllState state) {
        Map<String, Object> result = new HashMap<>();
        String existingOutput = getStringValue(state, "_outputContent");
        if (existingOutput == null || existingOutput.isEmpty()) {
            result.put("_outputContent", "很抱歉，基金购买未能完成。如有疑问，请咨询客户经理或拨打客服热线。");
        }
        result.put("_isFinal", true);
        return result;
    }

    // ==================== Skill 指令加载 ====================

    private String loadSkillContent(SkillRegistry registry, String skillName, String customerId, boolean english) {
        try {
            var metadata = registry.get(skillName);
            String content = metadata.isPresent()
                    ? com.mobileagent.app.skill.SkillContentLoader.load(metadata.get(), english)
                    : registry.readSkillContent(skillName);
            if (content == null || content.isBlank()) {
                recordLoadAttempt("not_found");
                return fallbackConfirmationPrompt(customerId, english);
            }
            recordLoadAttempt("loaded");
            return content.replace("{customerId}", customerId);
        } catch (Exception e) {
            recordLoadAttempt("error");
            return fallbackConfirmationPrompt(customerId, english);
        }
    }

    @HookPositions({HookPosition.BEFORE_AGENT, HookPosition.AFTER_AGENT})
    static final class ConfirmationSkillMetrics extends AgentHook {
        private static final String TIMING = "_bankConfirmationTiming";
        private static final String SKILL = "fund_purchase_confirmation";

        private final io.micrometer.core.instrument.MeterRegistry metrics;
        private final String timerOwner = java.util.UUID.randomUUID().toString();

        private final Tracer tracer;

        ConfirmationSkillMetrics(io.micrometer.core.instrument.MeterRegistry metrics) {
            this(metrics, null);
        }

        ConfirmationSkillMetrics(io.micrometer.core.instrument.MeterRegistry metrics, Tracer tracer) {
            this.metrics = metrics;
            this.tracer = tracer;
        }

        @Override public String getName() { return "FundPurchaseConfirmationMetrics"; }
        @Override public Map<String, KeyStrategy> getKeyStrategys() {
            return Map.of(TIMING, new ReplaceStrategy());
        }

        @Override public java.util.concurrent.CompletableFuture<Map<String, Object>> beforeAgent(
                OverAllState state, com.alibaba.cloud.ai.graph.RunnableConfig config) {
            SkillInvocationTrace.from(config).ifPresent(trace -> trace.start(tracer, SKILL,
                    metrics == null ? null : () -> recordExecution("error")));
            if (metrics == null) {
                return java.util.concurrent.CompletableFuture.completedFuture(Map.of());
            }
            metrics.counter("ai.skill.execution.started.total", "skill_name", SKILL).increment();
            return java.util.concurrent.CompletableFuture.completedFuture(Map.of(TIMING,
                    Map.of("owner", timerOwner, "monotonicStart", metrics.config().clock().monotonicTime())));
        }

        @Override public java.util.concurrent.CompletableFuture<Map<String, Object>> afterAgent(
                OverAllState state, com.alibaba.cloud.ai.graph.RunnableConfig config) {
            if (metrics != null) {
                long elapsed = elapsedNanos(state);
                Runnable success = () -> recordSuccess(elapsed);
                var invocation = SkillInvocationTrace.from(config);
                if (invocation.isPresent()) {
                    invocation.get().afterAgent(success);
                } else {
                    success.run();
                }
            }
            return java.util.concurrent.CompletableFuture.completedFuture(Map.of(TIMING, Map.of()));
        }

        private long elapsedNanos(OverAllState state) {
            Object timing = state.value(TIMING).orElse(null);
            if (timing instanceof Map<?, ?> start && timerOwner.equals(start.get("owner"))
                    && start.get("monotonicStart") instanceof Number nanos) {
                return metrics.config().clock().monotonicTime() - nanos.longValue();
            }
            return -1;
        }

        private void recordSuccess(long elapsed) {
            recordExecution("success");
            if (elapsed >= 0) {
                io.micrometer.core.instrument.Timer.builder("ai.skill.execution.duration")
                        .tag("skill_name", SKILL)
                        .publishPercentileHistogram()
                        .register(metrics)
                        .record(elapsed, java.util.concurrent.TimeUnit.NANOSECONDS);
            }
        }

        private void recordExecution(String outcome) {
            metrics.counter("ai.skill.execution.total", "skill_name", SKILL, "outcome", outcome).increment();
        }
    }

    private void recordLoadAttempt(String result) {
        if (skillMetrics != null) {
            skillMetrics.counter("ai.skill.load.attempt.total", "skill_name",
                    "fund_purchase_confirmation", "result", result).increment();
        }
    }

    private static String fallbackConfirmationPrompt(String customerId, boolean english) {
        return english
                ? "You are the fund purchase confirmation assistant. Customer ID: " + customerId
                : "你是基金购买确认助手。客户ID: " + customerId;
    }

    // ==================== 参数提取 prompt ====================

    @Override
    protected String buildExtractPrompt(String userInput) {
        if (com.mobileagent.app.i18n.AppLocale.isEnglish(com.mobileagent.app.i18n.TurnContext.locale()))
            return com.mobileagent.app.i18n.PromptTemplateResolver.resolve("extract-purchase", "en-US")
                    .replace("{user_input}", userInput == null ? "" : userInput);
        return """
                你是一个银行基金购买参数提取器。从用户输入中提取购买相关参数。
                用户输入: %s
                提取规则:
                - fundName: 基金名称或代码
                - amount: 购买金额（数字）
                - 只提取用户明确提到的参数，不猜测
                严格输出JSON: {"fundName": "...或null", "amount": 数字或null}
                """.formatted(userInput);
    }

    @Override
    protected Map<String, Object> parseExtractResult(String content) {
        Map<String, Object> result = new HashMap<>();
        try {
            String json = extractJson(content);
            var node = objectMapper.readTree(json);
            String fundName = rejectGenericFundName(getTextOrNull(node, "fundName"));
            // 「buy wealth」「买理财」这类泛称不是基金名：留空才能命中缺参追问，
            // 否则会被当成模糊查询 → 目录无匹配 → fundNotFound 反复否定用户输入。
            if (fundName != null) result.put("fundPurchase.fundName", fundName);
            if (node.has("amount") && !node.get("amount").isNull())
                result.put("fundPurchase.amount", node.get("amount").asText());
        } catch (Exception e) {
            log.warn("[WealthPurchaseGraph] Failed to parse extract result: {}", content, e);
        }
        return result;
    }

    private static final java.util.Set<String> GENERIC_PRODUCT_WORDS = java.util.Set.of(
            "理财", "理财产品", "基金", "股票", "保险", "黄金",
            "wealth", "wealth product", "wealth products", "fund", "funds",
            "stock", "stocks", "insurance", "gold");

    private static String rejectGenericFundName(String fundName) {
        if (fundName == null) return null;
        String normalized = fundName.trim().toLowerCase();
        return GENERIC_PRODUCT_WORDS.contains(normalized) ? null : fundName;
    }

    private String getTextOrNull(com.fasterxml.jackson.databind.JsonNode node, String field) {
        if (node.has(field) && !node.get(field).isNull()) {
            String text = node.get(field).asText();
            return (text != null && !text.isEmpty() && !"null".equalsIgnoreCase(text)) ? text : null;
        }
        return null;
    }

    // ==================== 通用 ask 逻辑 ====================

    private Map<String, Object> askExtractLogic(OverAllState state, String stateKey, String extractKey) {
        String userInput = getLatestInput(state);
        Map<String, Object> result = new HashMap<>();
        if (userInput == null || userInput.isEmpty()) return result;
        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            Object value = extracted.get(stateKey);
            if (value != null) result.put(stateKey, value);
        } catch (Exception e) {
            log.warn("[WealthPurchaseGraph] askExtractLogic failed for {}: {}", stateKey, e.getMessage());
        }
        result.put("_latestUserInput", "");
        return result;
    }

    // ==================== SubAgent 数据快照 ====================

    @Override
    protected Map<String, Object> extractSubAgentDataSnapshot(OverAllState state) {
        Map<String, Object> data = new HashMap<>();
        String fundName = getStringValue(state, "fundPurchase.fundName");
        if (fundName != null) data.put("fundName", fundName);
        Object amount = state.value("fundPurchase.amount").orElse(null);
        if (amount != null) data.put("amount", amount.toString());
        String orderId = getStringValue(state, "fundPurchase.orderId");
        if (orderId != null) data.put("orderId", orderId);
        return data;
    }

    // ==================== 辅助方法 ====================

    @Override
    protected CompileConfig createCompileConfig(String... interruptBeforeNodes) {
        return CompileConfig.builder()
                .saverConfig(createSaverConfig())
                .interruptBefore(interruptBeforeNodes)
                .recursionLimit(80)
                .withLifecycleListener(GraphTraceLifecycleListener.usingGlobalTelemetryWithoutNodeIo(getGraphName()))
                .build();
    }

    private boolean hasQuestion(OverAllState state) {
        String q = getStringValue(state, "_question");
        return q != null && !q.isEmpty();
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }

    private String customerIdOrFallback(OverAllState state) {
        String id = getStringValue(state, "fundPurchase.customerId");
        return (id != null && !id.isEmpty()) ? id : getCustomerId();
    }

    private Map<String, Object> filterNonNull(Map<String, Object> map) {
        Map<String, Object> result = new HashMap<>();
        if (map != null) {
            for (Map.Entry<String, Object> entry : map.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    result.put(entry.getKey(), entry.getValue());
                }
            }
        }
        return result;
    }

    private String formatFundChoiceQuestion(String candidatesJson, String locale) {
        try {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var list = mapper.readValue(candidatesJson,
                    new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() {});
            StringBuilder sb = new StringBuilder(Messages.get("purchase.fundChoice", locale)).append('\n');
            boolean english = com.mobileagent.app.i18n.AppLocale.isEnglish(locale);
            for (int i = 0; i < list.size(); i++) {
                String fundName = (String) list.get(i).get("fundName");
                String fundCode = (String) list.get(i).get("fundCode");
                sb.append(i + 1).append(". ")
                        .append(ProductView.customerName(fundName, locale))
                        .append(english ? " (" : "（").append(fundCode).append(english ? ")\n" : "）\n");
            }
            return sb.toString();
        } catch (Exception e) {
            return Messages.get("purchase.fundChoiceFallback", locale);
        }
    }

    private String[] matchFundFromCandidates(String userInput, String candidatesJson) {
        if (candidatesJson == null || candidatesJson.isEmpty()) return null;
        try {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var list = mapper.readValue(candidatesJson,
                    new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() {});
            // 尝试按序号
            try {
                int idx = Integer.parseInt(userInput.trim()) - 1;
                if (idx >= 0 && idx < list.size())
                    return new String[]{(String) list.get(idx).get("fundCode"), (String) list.get(idx).get("fundName")};
            } catch (NumberFormatException ignored) {}
            // 尝试按 fundCode 或 fundName 匹配
            for (var c : list) {
                String code = (String) c.get("fundCode");
                String name = (String) c.get("fundName");
                if ((code != null && userInput.contains(code)) || (name != null && userInput.contains(name))) {
                    return new String[]{code, name};
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private String formatAccountChoiceQuestion(String accountsJson, String locale) {
        try {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var list = mapper.readValue(accountsJson,
                    new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() {});
            StringBuilder sb = new StringBuilder(Messages.get("purchase.askAccount", locale)).append('\n');
            for (int i = 0; i < list.size(); i++) {
                var account = list.get(i);
                sb.append(i + 1).append(". ").append(accountLabel(account, locale)).append('\n');
            }
            return sb.toString();
        } catch (Exception e) {
            return Messages.get("purchase.askAccountFallback", locale);
        }
    }

    private static String accountLabel(Map<String, Object> account, String locale) {
        String type = String.valueOf(account.get("type"));
        String last4 = account.get("last4") == null ? "" : String.valueOf(account.get("last4"));
        if ("DEBIT_CARD".equals(type) && !last4.isBlank()) return Messages.get("account.debit", locale, last4);
        if ("WEALTH_ACCOUNT".equals(type) && !last4.isBlank()) return Messages.get("account.wealth", locale, last4);
        return String.valueOf(account.get("label"));
    }

    private String turnLocale(OverAllState state) {
        String locale = getStringValue(state, "turn.locale");
        return locale == null || locale.isBlank() ? "zh-CN" : locale;
    }

    private String[] matchAccountFromList(String userInput, String accountsJson) {
        if (accountsJson == null || accountsJson.isEmpty()) return null;
        try {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var list = mapper.readValue(accountsJson,
                    new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() {});
            if (list.size() == 1) {
                return new String[]{(String) list.get(0).get("accountId"), (String) list.get(0).get("label")};
            }
            if (userInput == null) return null;
            // 按 last4
            for (var a : list) {
                String last4 = (String) a.get("last4");
                if (last4 != null && userInput.contains(last4)) {
                    return new String[]{(String) a.get("accountId"), (String) a.get("label")};
                }
            }
            // 按序号
            try {
                int idx = Integer.parseInt(userInput.trim()) - 1;
                if (idx >= 0 && idx < list.size()) {
                    return new String[]{(String) list.get(idx).get("accountId"), (String) list.get(idx).get("label")};
                }
            } catch (NumberFormatException ignored) {}
            // 按类型关键词
            for (var a : list) {
                String type = (String) a.get("type");
                String label = (String) a.get("label");
                if (label != null && userInput.contains(label.substring(0, Math.min(4, label.length())))) {
                    return new String[]{(String) a.get("accountId"), label};
                }
            }
        } catch (Exception ignored) {}
        return null;
    }
}
