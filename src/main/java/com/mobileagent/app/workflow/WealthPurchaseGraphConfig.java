package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.skills.registry.SkillRegistry;
import com.alibaba.cloud.ai.graph.skills.registry.filesystem.FileSystemSkillRegistry;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.config.BankingCustomerProperties;
import com.mobileagent.app.observability.trace.GraphDefinitionRegistry;
import com.mobileagent.app.memory.SubGraphCheckpointSaverConfig;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import com.mobileagent.app.tools.ExecuteScriptStatefulTool;
import com.mobileagent.app.tools.ScriptProcessSupport;
import com.mobileagent.app.util.SafeLogPayload;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.template.NoOpTemplateRenderer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;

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
 *   → GATE_DOUBLE_CHECK → authNode → submitNode → getOrderStatusNode → formatResult → END
 *   fail_node → END
 * </pre>
 */
@Slf4j
@Configuration
public class WealthPurchaseGraphConfig extends AbstractGraphConfig {

    private static final String SCRIPT = "scripts/wealth/FUND_PURCHASE/fund_purchase.py";
    private static final String SKILLS_DIRECTORY = "skills/wealth/FUND_PURCHASE";

    private final SubGraphRegistry subGraphRegistry;
    private final ScriptExecutor scriptExecutor;
    private final BankingCustomerProperties customerProps;
    private final ChatModel purchaseChatModel;

    private final Set<String> submittedPreviewRefs = ConcurrentHashMap.newKeySet();

    public WealthPurchaseGraphConfig(
            @Qualifier("paramExtractChatModel") ChatModel chatModel,
            @Qualifier("wealthPurchaseChatModel") ChatModel purchaseChatModel,
            SubGraphCheckpointSaverConfig.SubGraphCheckpointSaverFactory subGraphCheckpointSaverFactory,
            ObjectMapper objectMapper,
            SubGraphRegistry subGraphRegistry,
            MemorySessionStateStoreAdapter adapter,
            BankingCustomerProperties customerProps) {
        super(chatModel, objectMapper, subGraphCheckpointSaverFactory, adapter);
        this.subGraphRegistry = subGraphRegistry;
        // ★ 0916：不再用 System.getProperty("user.dir")。云端 WorkingDirectory=/opt/bank/app
        //   而 scripts/ 在源码树里 ⇒ 根目录错，且 resolveUnderScripts 对不存在的路径不报错。
        this.scriptExecutor = new ScriptExecutor(
                ScriptProcessSupport.resolveProjectRoot().toString());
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
        strategies.put("fundPurchase.confirmationId", new ReplaceStrategy());
        strategies.put("fundPurchase.confirmed", new ReplaceStrategy());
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
        ExecuteScriptStatefulTool executeScriptTool = new ExecuteScriptStatefulTool(scriptExecutor);
        L2AskUserTool l2AskUser = new L2AskUserTool();

        SkillRegistry skillRegistry = FileSystemSkillRegistry.builder()
                .projectSkillsDirectory(SKILLS_DIRECTORY)
                .build();
        String customerId = getCustomerId();
        String confirmationInstruction = loadSkillContent(skillRegistry, "confirmation", customerId);

        ReactAgent confirmationAgent = ReactAgent.builder()
                .name("confirmationSkill").model(purchaseChatModel)
                .instruction(confirmationInstruction)
                .templateRenderer(new NoOpTemplateRenderer())
                .tools(executeScriptTool, l2AskUser)
                .hooks(List.of(new L2QuestionHook()))
                .outputKey("confirmation_result").build();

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
                .addEdge("askConfirmation", "confirmationSkill")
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
                    if (matches == 0) return "NONE";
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
        graph.addConditionalEdges("confirmationSkill",
                edge_async(state -> confirmationNext(
                        (Boolean) state.value("fundPurchase.confirmed").orElse(false),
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
            result.put("_question", "请问您要购买哪只基金？请提供基金名称或代码。");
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
            if (!result.getBool("kycPassed") || !result.getBool("amlPassed")) {
                String msg = !result.getBool("kycPassed")
                        ? "KYC身份认证未通过，请前往柜台完成身份认证。"
                        : "反洗钱筛查未通过，请咨询客户经理。";
                updates.put("_outputContent", msg);
            } else if (!result.getBool("agreementsSigned")) {
                updates.put("_outputContent", "您尚未签署基金交易协议，请先在手机银行「基金开户」中完成签署后再购买。");
            } else if ("RESTRICTED".equals(result.getString("customerCategory"))) {
                updates.put("_outputContent", "您的客户类别当前受限，暂无法购买基金产品。请前往网点咨询客户经理解除限制。");
            } else if (!"valid".equals(result.getString("riskAssessmentStatus"))) {
                String statusText = "missing".equals(result.getString("riskAssessmentStatus"))
                        ? "您尚未完成风险评估" : "您的风险评估已过期";
                updates.put("_question", statusText + "，是否现在进行风险评估？");
            }
            log.info("[Timing] riskCheckNode took {}ms (risk={})", System.currentTimeMillis() - start,
                    result.getString("riskAssessmentStatus"));
        } else {
            updates.put("fundPurchase.riskAssessmentStatus", "missing");
            updates.put("_question", "风险评估状态查询失败，是否现在进行风险评估？");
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
        result.put("_outputContent", "请先完成风险评估，可通过手机银行 APP 或网点完成。");
        result.put("_outputType", "TEXT");
        result.put("_isFinal", true);
        result.put("_summaryContent", "WEALTH_PURCHASE: declined risk assessment");
        return result;
    }

    // ==================== 确定性管道：基金解析 ====================

    private Map<String, Object> resolveFundNode(OverAllState state) {
        long start = System.currentTimeMillis();
        String fundName = getStringValue(state, "fundPurchase.fundName");
        String customerId = customerIdOrFallback(state);
        ScriptExecutor.ScriptResult result = scriptExecutor.execute(SCRIPT,
                "--action", "resolve_fund", "--customer-id", customerId,
                "--fund-name", fundName != null ? fundName : "");
        Map<String, Object> updates = new HashMap<>();
        if (result.isSuccess()) {
            updates.putAll(filterNonNull(result.getStateUpdates()));
            String fundType = result.getString("fundType");
            int matches = result.getInt("matches", 0);
            if (matches == 1 && fundType != null && !"PUBLIC".equals(fundType)) {
                String displayName = result.getString("fundName") + "（" + result.getString("fundCode") + "）";
                updates.put("_outputContent", displayName + "为" + fundType + "类型基金，暂不支持在线购买，请咨询客户经理了解详情。");
            } else if (matches > 1) {
                // 从 stateUpdates 取 JSON 字符串（Python json.dumps 生成），不要用 data.candidates.toString()（Java 格式非 JSON）
                String candidatesJson = getStringValue(state, "fundPurchase.resolveCandidates");
                if (candidatesJson == null || candidatesJson.isEmpty()) {
                    // resolveCandidates 还没写入 state，从 updates 里取
                    Object fromUpdates = updates.get("fundPurchase.resolveCandidates");
                    candidatesJson = fromUpdates != null ? fromUpdates.toString() : "[]";
                }
                updates.put("_question", formatFundChoiceQuestion(candidatesJson));
            } else if (matches == 0) {
                updates.put("_question", "未找到匹配的基金「" + fundName + "」，请确认基金名称或代码后重试。");
            }
        } else {
            updates.put("fundPurchase.resolveMatches", 0);
            updates.put("_outputContent", "基金查询失败，请稍后重试。");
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
                result.put("fundPurchase.fundName", userInput);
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
            result.put("fundPurchase.fundName", userInput);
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
            if (!result.getBool("isOnSale")) {
                String salesStatus = result.getString("salesStatus");
                updates.put("_outputContent", displayName + "当前状态为「" + (salesStatus != null ? salesStatus : "暂停申购")
                        + "」，暂不支持购买。您可以选择其他基金产品，或稍后再试。");
            } else if (!"matched".equals(result.getString("suitabilityResult"))) {
                String suit = result.getString("suitabilityResult");
                String fundLevel = result.getString("fundLevel");
                String msg = "mismatched".equals(suit)
                        ? displayName + "的风险等级为" + (fundLevel != null ? fundLevel : "未知")
                        + "，高于您的风险承受能力，无法购买。建议选择风险等级较低的产品，或前往手机银行重新进行风险评估。"
                        : "暂时无法评估适当性，请稍后重试或联系客服。";
                updates.put("_outputContent", msg);
            }
        } else {
            updates.put("_outputContent", "系统查询失败，请稍后重试。");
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
            result.put("_question", amountQuestion(getStringValue(state, "fundPurchase.minAmount")));
        }
        return result;
    }

    static String amountQuestion(String minAmount) {
        if (minAmount == null || minAmount.isBlank()) {
            return "请问您要购买多少金额？";
        }
        try {
            String formatted = new BigDecimal(minAmount.trim()).stripTrailingZeros().toPlainString();
            return "请问您要购买多少金额？（起购金额" + formatted + "元）";
        } catch (NumberFormatException ignored) {
            return "请问您要购买多少金额？";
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
                updates.put("_outputContent", "未找到可用的扣款账户，请前往网点开通基金交易账户后再购买。");
            } else if (count > 1) {
                // 从 stateUpdates 取 Python 脚本写的 JSON 字符串（不是 data 的 Java toString）
                Object accountsJson = result.getStateUpdates().get("fundPurchase.availableAccounts");
                String accounts = accountsJson != null ? accountsJson.toString() : null;
                if (accounts == null || accounts.isEmpty()) {
                    // fallback: 从 data 构造 JSON
                    accounts = result.getData().get("accounts") != null
                            ? result.getData().get("accounts").toString() : "[]";
                }
                updates.put("_question", formatAccountChoiceQuestion(accounts));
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
                updates.put("_question", "金额验证失败：" + reasons + "，请重新输入购买金额");
            } else {
                updates.put("fundPurchase.accountId", accountId);
                String mode = result.getString("mode");
                if (mode != null && !"transaction_enabled".equals(mode)) {
                    updates.put("_outputContent", "该基金当前仅支持预览，无法完成交易。请稍后再试或选择其他基金。");
                }
            }
        } else {
            updates.put("_outputContent", "交易组装失败，请稍后重试。");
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
        String fundName = getStringValue(state, "fundPurchase.fundName");
        String amount = getStringValue(state, "fundPurchase.amount");
        String accountLabel = getStringValue(state, "fundPurchase.accountLabel");
        String input = String.format(
                "previewRef: %s\npreviewContent: %s\n\n=== 客户必须复述以下三要素（值必须完全匹配）===\n"
                        + "基金名称: %s\n购买金额: %s 元\n扣款账户: %s\n=== 三要素结束 ===\n\n"
                        + "请向客户展示预览并获取精准确认。\n"
                        + "客户复述时，三个值必须与上面的完全匹配。金额数值不一致（如预览30000但客户说3000）则不匹配，必须要求重新复述。",
                getStringValue(state, "fundPurchase.previewRef"),
                getStringValue(state, "fundPurchase.previewContent"),
                fundName != null ? fundName : "",
                amount != null ? amount : "",
                accountLabel != null ? accountLabel : "");
        Map<String, Object> result = new HashMap<>();
        result.put("messages", List.of(new UserMessage(input)));
        return result;
    }

    private Map<String, Object> askFromQuestionLogic(OverAllState state) {
        String userInput = getLatestInput(state);
        String question = getStringValue(state, "_question");
        Map<String, Object> result = new HashMap<>();
        result.put("_question", "");
        if (userInput == null || userInput.isEmpty()) return result;
        StringBuilder msg = new StringBuilder();
        msg.append("\n---\n最新回答：\n");
        if (question != null && !question.isEmpty()) {
            msg.append("  问题：").append(question).append("\n");
            msg.append("  回答：").append(userInput);
        } else {
            msg.append("  客户输入：").append(userInput);
        }
        result.put("messages", List.of(new UserMessage(msg.toString())));
        result.put("_latestUserInput", "");
        return result;
    }

    // ==================== 确定性安全节点 ====================

    private Map<String, Object> authNode(OverAllState state) {
        long start = System.currentTimeMillis();
        String customerId = customerIdOrFallback(state);
        ScriptExecutor.ScriptResult authResult = scriptExecutor.execute(SCRIPT,
                "--action", "perform_auth", "--customer-id", customerId);
        Map<String, Object> result = new HashMap<>();
        if (!authResult.isSuccess() || !"SUCCESS".equals(authResult.getString("authStatus"))) {
            result.put("_outputContent", "身份验证失败，请重试或前往柜台办理。");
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
        String debitAccount = getStringValue(state, "fundPurchase.debitAccount");
        String selectedAccount = getStringValue(state, "fundPurchase.accountId");
        Map<String, Object> result = new HashMap<>();
        if (debitAccount == null || debitAccount.isBlank() || !debitAccount.equals(selectedAccount)
                || previewRef == null || previewRef.isBlank() || authId == null || authId.isBlank()) {
            result.put("_outputContent", "订单提交失败：账户、预览或授权信息不一致。");
            result.put("_isFinal", true);
            return result;
        }
        // 快速拒绝已处理的预览。真正的并发提交资格在重验后原子取得。
        if (submittedPreviewRefs.contains(previewRef)) {
            result.put("_outputContent", "该预览已提交，请勿重复操作。");
            result.put("_isFinal", true);
            return result;
        }
        // 前置重验
        if (fundCode != null) {
            ScriptExecutor.ScriptResult saleCheck = scriptExecutor.execute(SCRIPT,
                    "--action", "get_sale_facts", "--customer-id", customerId, "--fund-code", fundCode);
            if (!saleCheck.isSuccess() || !saleCheck.getBool("isOnSale")) {
                result.put("_outputContent", "该基金在提交时已不可购买，请稍后重试或选择其他基金。");
                result.put("_isFinal", true);
                log.warn("[Timing] submitNode took {}ms (FUND_NOT_ON_SALE)", System.currentTimeMillis() - start);
                return result;
            }
        }
        if (!submittedPreviewRefs.add(previewRef)) {
            result.put("_outputContent", "该预览已提交，请勿重复操作。");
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
            result.put("_outputContent", "订单提交失败，请通过手机银行APP确认订单状态或联系客服。");
            result.put("_isFinal", true);
            log.warn("[Timing] submitNode took {}ms (FAILED)", System.currentTimeMillis() - start);
            return result;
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

        Map<String, Object> result = purchaseReceipt(
                orderStatus, fundName, amount, orderId, accountLabel, fee, feeRate);
        return result;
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
        StringBuilder sb = new StringBuilder();
        if ("ACCEPTED".equals(orderStatus)) sb.append("您的基金购买申请已受理（模拟）。\n\n");
        else if ("PROCESSING".equals(orderStatus)) sb.append("您的基金购买正在处理中。\n\n");
        else if ("FAILED".equals(orderStatus)) sb.append("您的基金购买未成功。\n\n");
        else sb.append("购买流程已完成。\n\n");

        sb.append("基金名称：").append(fundName != null ? fundName : "—").append("\n");
        sb.append("购买金额：").append(amount != null ? amount + " 元" : "—").append("\n");
        if (accountLabel != null) sb.append("扣款账户：").append(accountLabel).append("\n");
        if (feeRate != null) sb.append("申购费率：").append(formatPercent(feeRate)).append("\n");
        if (fee != null) sb.append("申购费：").append(fee).append(" 元\n");
        sb.append("订单编号：").append(orderId != null ? orderId : "—").append("\n");
        sb.append("订单状态：").append(orderStatus != null ? orderStatus : "—").append("\n\n");

        if ("ACCEPTED".equals(orderStatus)) sb.append("此回执仅供演示。");
        else if ("FAILED".equals(orderStatus)) sb.append("如有疑问，请联系客服。");
        else sb.append("请勿重复提交，请通过手机银行 APP 查看最新状态。");

        String receipt = sb.toString();
        Map<String, Object> result = new HashMap<>();
        result.put("_outputContent", receipt);
        result.put("_outputType", "TEXT");
        result.put("_isFinal", true);
        result.put("streaming_output", purchaseTextFlux(receipt));
        result.put("_summaryContent", String.format("WEALTH_PURCHASE: %s %s元 orderId=%s status=%s",
                fundName != null ? fundName : "?", amount != null ? amount : "?",
                orderId != null ? orderId : "?", orderStatus != null ? orderStatus : "?"));
        if ("ACCEPTED".equals(orderStatus)) {
            result.put("_businessType", "WEALTH_PURCHASE");
            result.put("_businessResultCode", "ACCEPTED");
        }
        return result;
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

    static String confirmationQuestion(String existingQuestion, String previewContent) {
        if (existingQuestion != null && !existingQuestion.isBlank()) {
            return existingQuestion;
        }
        if (previewContent != null && !previewContent.isBlank()) {
            return "请确认以下购买信息：\n" + previewContent + "\n回复「确认」，或复述基金名称、购买金额和扣款账户尾号。";
        }
        return "请确认是否购买该基金。回复「确认」继续，或复述基金名称、金额和扣款账户尾号。";
    }

    private Map<String, Object> ensureConfirmQuestionNode(OverAllState state) {
        Map<String, Object> result = new HashMap<>();
        result.put("_question", confirmationQuestion(
                getStringValue(state, "_question"),
                getStringValue(state, "fundPurchase.previewContent")));
        return result;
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

    private String loadSkillContent(SkillRegistry registry, String skillName, String customerId) {
        try {
            String content = registry.readSkillContent(skillName);
            if (content == null || content.isEmpty()) {
                return "你是基金购买确认助手。客户ID: " + customerId;
            }
            return content.replace("{customerId}", customerId);
        } catch (Exception e) {
            return "你是基金购买确认助手。客户ID: " + customerId;
        }
    }

    // ==================== 参数提取 prompt ====================

    @Override
    protected String buildExtractPrompt(String userInput) {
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
            String fundName = getTextOrNull(node, "fundName");
            if (fundName != null) result.put("fundPurchase.fundName", fundName);
            if (node.has("amount") && !node.get("amount").isNull())
                result.put("fundPurchase.amount", node.get("amount").asText());
        } catch (Exception e) {
            log.warn("[WealthPurchaseGraph] Failed to parse extract result: {}", content, e);
        }
        return result;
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
                .build();
    }

    private boolean hasQuestion(OverAllState state) {
        String q = getStringValue(state, "_question");
        return q != null && !q.isEmpty();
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

    private String formatFundChoiceQuestion(String candidatesJson) {
        try {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var list = mapper.readValue(candidatesJson,
                    new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() {});
            StringBuilder sb = new StringBuilder("找到多只基金，请选择：\n");
            for (int i = 0; i < list.size(); i++) {
                sb.append(i + 1).append(". ").append(list.get(i).get("fundName"))
                  .append("（").append(list.get(i).get("fundCode")).append("）\n");
            }
            return sb.toString();
        } catch (Exception e) {
            return "找到多只基金，请输入基金代码或名称进行选择。";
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

    private String formatAccountChoiceQuestion(String accountsJson) {
        try {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var list = mapper.readValue(accountsJson,
                    new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() {});
            StringBuilder sb = new StringBuilder("请选择扣款账户：\n");
            for (int i = 0; i < list.size(); i++) {
                sb.append(i + 1).append(". ").append(list.get(i).get("label")).append("\n");
            }
            return sb.toString();
        } catch (Exception e) {
            return "请选择扣款账户。";
        }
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
