package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.memory.SubGraphCheckpointSaverConfig;
import com.mobileagent.app.observability.trace.GraphDefinitionRegistry;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.banking.BankingPort;
import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import com.mobileagent.app.tools.ScriptProcessSupport;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.mobileagent.app.execution.CancellableNode.node_async;

/**
 * 风险评估Graph配置 - 正式风险问卷+评分算法 (合规)
 *
 * 节点流程:
 * START → extractParams → paramRouter → askAge (interruptBefore)
 *                                    ↘ askIncomeStability (interruptBefore)
 *                                    ↘ askInvestmentExperience (interruptBefore)
 *                                    ↘ askLossTolerance (interruptBefore)
 *                                    ↘ executeRiskAssessment → END
 *                                    ↘ cancelExecution → END (_cancelSignal)
 * askAge/askIncomeStability/askInvestmentExperience/askLossTolerance → paramRouter (循环)
 */
@Slf4j
@Configuration
public class RiskAssessmentGraphConfig extends AbstractGraphConfig {

    private final BankingPort mockBankingService;
    private final SubGraphRegistry subGraphRegistry;

    public RiskAssessmentGraphConfig(@Qualifier("paramExtractChatModel") ChatModel chatModel,
                                      SubGraphCheckpointSaverConfig.SubGraphCheckpointSaverFactory subGraphCheckpointSaverFactory,
                                      BankingPort mockBankingService,
                                      ObjectMapper objectMapper,
                                      SubGraphRegistry subGraphRegistry,
                                      MemorySessionStateStoreAdapter adapter) {
        super(chatModel, objectMapper, subGraphCheckpointSaverFactory, adapter);
        this.mockBankingService = mockBankingService;
        this.subGraphRegistry = subGraphRegistry;
    }

    @Override
    protected String getGraphName() {
        return "RiskAssessmentGraph";
    }

    @Override
    protected String getCancelDetectionContext() {
        return "正在进行风险承受能力评估问卷";
    }

    @Override
    protected List<String> getCancelKeywords() {
        List<String> keywords = new ArrayList<>(super.getCancelKeywords());
        keywords.addAll(List.of("不评估了", "取消评估", "不想评估"));
        return keywords;
    }

    @Override
    protected void registerCustomKeys(Map<String, KeyStrategy> strategies) {
        strategies.put("risk.ageRange", new ReplaceStrategy());
        strategies.put("risk.incomeStability", new ReplaceStrategy());
        strategies.put("risk.investmentExperience", new ReplaceStrategy());
        strategies.put("risk.lossTolerance", new ReplaceStrategy());
    }

    @Bean("riskAssessmentGraph")
    public CompiledGraph riskAssessmentGraph() throws GraphStateException {
        Map<String, String> paramEdges = new HashMap<>(Map.of(
                "ASK_AGE", "askAge",
                "ASK_INCOME_STABILITY", "askIncomeStability",
                "ASK_INVESTMENT_EXPERIENCE", "askInvestmentExperience",
                "ASK_LOSS_TOLERANCE", "askLossTolerance",
                "ALL_GOOD", "executeRiskAssessment"
        ));
        addCancelEdge(paramEdges);

        StateGraph graph = new StateGraph(createKeyStrategyFactory())
                .addNode("extractParams", node_async(this::extractParamsNode))
                .addNode("paramRouter", node_async(this::paramRouterNode))
                .addNode("askAge", askNode("askAge", this::askAgeLogic))
                .addNode("askIncomeStability", askNode("askIncomeStability", this::askIncomeStabilityLogic))
                .addNode("askInvestmentExperience", askNode("askInvestmentExperience", this::askInvestmentExperienceLogic))
                .addNode("askLossTolerance", askNode("askLossTolerance", this::askLossToleranceLogic))
                .addNode("executeRiskAssessment", node_async(this::executeRiskAssessmentNode))
                .addEdge(START, "extractParams")
                .addEdge("extractParams", "paramRouter")
                .addConditionalEdges("paramRouter", createCancelAwareRouter(), paramEdges)
                .addEdge("executeRiskAssessment", END);

        addCancelNode(graph);

        // ask节点条件路由
        addAskConditionalEdges(graph, "askAge");
        addAskConditionalEdges(graph, "askIncomeStability");
        addAskConditionalEdges(graph, "askInvestmentExperience");
        addAskConditionalEdges(graph, "askLossTolerance");

        GraphDefinitionRegistry.register(getGraphName(), graph); // 0906 P1-1：图定义快照（B-3 解法）

        CompiledGraph compiled = graph.compile(createInterruptCompileConfig());
        subGraphRegistry.bindGraph("WEALTH_RISK_ASSESSMENT", compiled);

        log.info("[RiskAssessmentGraph] Compiled successfully with interruptBefore + ask→END + cancel routing");
        return compiled;
    }

    // ==================== 节点实现 ====================

    private Map<String, Object> extractParamsNode(OverAllState state) {
        Map<String, Object> cancelResult = cancelAwareExtractParams(state);
        if (cancelResult != null) return cancelResult;

        String userInput = getLatestInput(state);
        log.info("[RiskAssessmentGraph.extractParams] inputChars={}", userInput == null ? 0 : userInput.length());

        Map<String, Object> result = new HashMap<>();
        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            mergeExtractedWithoutOverwrite(result, extracted, state);
            log.info("[RiskAssessmentGraph.extractParams] extracted: {}", extracted);
        } catch (Exception e) {
            log.error("[RiskAssessmentGraph.extractParams] LLM extraction failed", e);
        }
        return result;
    }

    private Map<String, Object> paramRouterNode(OverAllState state) {
        Map<String, Object> cancelResult = cancelAwareParamRouter(state);
        if (cancelResult != null) return cancelResult;

        String ageRange = getStringValue(state, "risk.ageRange");
        String incomeStability = getStringValue(state, "risk.incomeStability");
        String investmentExperience = getStringValue(state, "risk.investmentExperience");
        String lossTolerance = getStringValue(state, "risk.lossTolerance");
        String locale = getStringValue(state, "turn.locale");

        Map<String, Object> result = new HashMap<>();
        if (ageRange == null || ageRange.isEmpty()) {
            result.put("_question", askQuestion("ASK_AGE", locale));
            result.put("_paramName", "ASK_AGE");
            log.info("[RiskAssessmentGraph.paramRouter] Missing ageRange → ASK_AGE");
        } else if (incomeStability == null || incomeStability.isEmpty()) {
            result.put("_question", askQuestion("ASK_INCOME_STABILITY", locale));
            result.put("_paramName", "ASK_INCOME_STABILITY");
            log.info("[RiskAssessmentGraph.paramRouter] Missing incomeStability → ASK_INCOME_STABILITY");
        } else if (investmentExperience == null || investmentExperience.isEmpty()) {
            result.put("_question", askQuestion("ASK_INVESTMENT_EXPERIENCE", locale));
            result.put("_paramName", "ASK_INVESTMENT_EXPERIENCE");
            log.info("[RiskAssessmentGraph.paramRouter] Missing investmentExperience → ASK_INVESTMENT_EXPERIENCE");
        } else if (lossTolerance == null || lossTolerance.isEmpty()) {
            result.put("_question", askQuestion("ASK_LOSS_TOLERANCE", locale));
            result.put("_paramName", "ASK_LOSS_TOLERANCE");
            log.info("[RiskAssessmentGraph.paramRouter] Missing lossTolerance → ASK_LOSS_TOLERANCE");
        } else {
            result.put("_question", null);
            result.put("_paramName", "ALL_GOOD");
            log.info("[RiskAssessmentGraph.paramRouter] All params present → ALL_GOOD");
        }
        return result;
    }

    private Map<String, Object> askAgeLogic(OverAllState state) {
        String userInput = getLatestInput(state);
        log.info("[RiskAssessmentGraph.askAge] inputChars={}", userInput == null ? 0 : userInput.length());

        Map<String, Object> result = new HashMap<>();
        if (userInput == null || userInput.isEmpty()) {
            log.info("[RiskAssessmentGraph.askAge] No user input, will route to END");
            return result;
        }

        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            String ageRange = (String) extracted.get("risk.ageRange");
            if (ageRange != null && !ageRange.isEmpty()) {
                result.put("risk.ageRange", ageRange);
                log.info("[RiskAssessmentGraph.askAge] Extracted ageRange={}", ageRange);
            }
        } catch (Exception e) {
            log.error("[RiskAssessmentGraph.askAge] Extraction failed", e);
        }
        result.put("_latestUserInput", "");
        return result;
    }

    private Map<String, Object> askIncomeStabilityLogic(OverAllState state) {
        String userInput = getLatestInput(state);
        log.info("[RiskAssessmentGraph.askIncomeStability] inputChars={}", userInput == null ? 0 : userInput.length());

        Map<String, Object> result = new HashMap<>();
        if (userInput == null || userInput.isEmpty()) {
            log.info("[RiskAssessmentGraph.askIncomeStability] No user input, will route to END");
            return result;
        }

        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            String incomeStability = (String) extracted.get("risk.incomeStability");
            if (incomeStability != null && !incomeStability.isEmpty()) {
                result.put("risk.incomeStability", incomeStability);
                log.info("[RiskAssessmentGraph.askIncomeStability] Extracted incomeStability={}", incomeStability);
            }
        } catch (Exception e) {
            log.error("[RiskAssessmentGraph.askIncomeStability] Extraction failed", e);
        }
        result.put("_latestUserInput", "");
        return result;
    }

    private Map<String, Object> askInvestmentExperienceLogic(OverAllState state) {
        String userInput = getLatestInput(state);
        log.info("[RiskAssessmentGraph.askInvestmentExperience] inputChars={}", userInput == null ? 0 : userInput.length());

        Map<String, Object> result = new HashMap<>();
        if (userInput == null || userInput.isEmpty()) {
            log.info("[RiskAssessmentGraph.askInvestmentExperience] No user input, will route to END");
            return result;
        }

        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            String investmentExperience = (String) extracted.get("risk.investmentExperience");
            if (investmentExperience != null && !investmentExperience.isEmpty()) {
                result.put("risk.investmentExperience", investmentExperience);
                log.info("[RiskAssessmentGraph.askInvestmentExperience] Extracted investmentExperience={}", investmentExperience);
            }
        } catch (Exception e) {
            log.error("[RiskAssessmentGraph.askInvestmentExperience] Extraction failed", e);
        }
        result.put("_latestUserInput", "");
        return result;
    }

    private Map<String, Object> askLossToleranceLogic(OverAllState state) {
        String userInput = getLatestInput(state);
        log.info("[RiskAssessmentGraph.askLossTolerance] inputChars={}", userInput == null ? 0 : userInput.length());

        Map<String, Object> result = new HashMap<>();
        if (userInput == null || userInput.isEmpty()) {
            log.info("[RiskAssessmentGraph.askLossTolerance] No user input, will route to END");
            return result;
        }

        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            String lossTolerance = (String) extracted.get("risk.lossTolerance");
            if (lossTolerance != null && !lossTolerance.isEmpty()) {
                result.put("risk.lossTolerance", lossTolerance);
                log.info("[RiskAssessmentGraph.askLossTolerance] Extracted lossTolerance={}", lossTolerance);
            }
        } catch (Exception e) {
            log.error("[RiskAssessmentGraph.askLossTolerance] Extraction failed", e);
        }
        result.put("_latestUserInput", "");
        return result;
    }

    private Map<String, Object> executeRiskAssessmentNode(OverAllState state) {
        // 复用 RiskAssessmentSubgraphBuilder 的评分逻辑（Python + SQLite）
        String customerId = getStringValue(state, "fundPurchase.customerId");
        if (customerId == null || customerId.isEmpty()) customerId = "沈砚";

        String scriptPath = "scripts/wealth/FUND_PURCHASE/fund_purchase.py";
        ScriptExecutor scriptExecutor = new ScriptExecutor(
                ScriptProcessSupport.resolveProjectRoot().toString());
        Map<String, Object> scoringResult = RiskAssessmentSubgraphBuilder.scoreRisk(
                state, scriptExecutor, scriptPath, customerId);

        Map<String, Object> result = new HashMap<>();
        result.putAll(scoringResult);

        String riskLevel = scoringResult.get("fundPurchase.customerRiskLevel") != null
                ? scoringResult.get("fundPurchase.customerRiskLevel").toString() : "未知";
        result.put("_outputContent", completionText(riskLevel, getStringValue(state, "turn.locale")));
        result.put("_outputType", "TEXT");
        result.put("_isFinal", true);
        result.put("_summaryContent", "WEALTH_RISK_ASSESSMENT: riskLevel=" + riskLevel);
        return result;
    }

    /** 问卷文案按 turn.locale 输出；中文分支与历史原文逐字一致。 */
    static String askQuestion(String paramName, String locale) {
        String bundleLocale = com.mobileagent.app.i18n.AppLocale.isEnglish(locale)
                ? com.mobileagent.app.i18n.AppLocale.EN : com.mobileagent.app.i18n.AppLocale.ZH;
        String key = switch (paramName) {
            case "ASK_AGE" -> "risk.askAge";
            case "ASK_INCOME_STABILITY" -> "risk.askIncome";
            case "ASK_INVESTMENT_EXPERIENCE" -> "risk.askExperience";
            case "ASK_LOSS_TOLERANCE" -> "risk.askLossTolerance";
            default -> throw new IllegalArgumentException("Unknown risk question: " + paramName);
        };
        return com.mobileagent.app.i18n.Messages.get(key, bundleLocale);
    }

    /** 评分完成语：英文把内部风险等级投影为展示值，中文保持原值。 */
    static String completionText(String riskLevel, String locale) {
        boolean english = com.mobileagent.app.i18n.AppLocale.isEnglish(locale);
        String shown = english
                ? com.mobileagent.app.i18n.DisplayPhrases.assessmentRiskLevel(riskLevel)
                : riskLevel;
        if (english && (shown == null || shown.isBlank() || "未知".equals(shown))) {
            shown = "unknown";
        }
        return com.mobileagent.app.i18n.Messages.get("risk.assessmentComplete",
                english ? com.mobileagent.app.i18n.AppLocale.EN : com.mobileagent.app.i18n.AppLocale.ZH,
                shown);
    }

    // ==================== SubAgent数据快照 ====================

    @Override
    protected Map<String, Object> extractSubAgentDataSnapshot(OverAllState state) {
        Map<String, Object> data = new HashMap<>();
        String ageRange = getStringValue(state, "risk.ageRange");
        if (ageRange != null && !ageRange.isEmpty()) data.put("ageRange", ageRange);
        String incomeStability = getStringValue(state, "risk.incomeStability");
        if (incomeStability != null && !incomeStability.isEmpty()) data.put("incomeStability", incomeStability);
        String investmentExperience = getStringValue(state, "risk.investmentExperience");
        if (investmentExperience != null && !investmentExperience.isEmpty()) data.put("investmentExperience", investmentExperience);
        String lossTolerance = getStringValue(state, "risk.lossTolerance");
        if (lossTolerance != null && !lossTolerance.isEmpty()) data.put("lossTolerance", lossTolerance);
        return data;
    }

    // ==================== RiskAssessment特有方法 ====================

    @Override
    protected String buildExtractPrompt(String userInput) {
        if (com.mobileagent.app.i18n.AppLocale.isEnglish(com.mobileagent.app.i18n.TurnContext.locale()))
            return com.mobileagent.app.i18n.PromptTemplateResolver.resolve("extract-risk", "en-US")
                    .replace("{user_input}", userInput == null ? "" : userInput);
        return """
            你是一个银行风险评估问卷参数提取器。从用户输入中提取风险评估相关参数。

            用户输入: %s

            提取规则:
            - ageRange: 年龄段,保留用户的原始表述,如"<30"、"30-45"、"45-60"、">60"
              如果用户说"30岁以下" → "<30"
              如果用户说"30到45岁" → "30-45"
              如果用户说"45到60岁" → "45-60"
              如果用户说"60岁以上" → ">60"
            - incomeStability: 收入稳定性,只能为"稳定"、"一般"、"不稳定"之一
              如果用户说"收入高""工资稳定" → 稳定
              如果用户说"还行""一般" → 一般
              如果用户说"不稳定""时多时少" → 不稳定
            - investmentExperience: 投资经验,保留用户的原始表述,如"无"、"1-3年"、"3年以上"、"丰富"
              如果用户说"没投过""没有经验" → 无
              如果用户说"一两年""1到3年" → 1-3年
              如果用户说"三年以上""很多年" → 3年以上
              如果用户说"经验丰富""老股民" → 丰富
            - lossTolerance: 亏损承受力,保留用户的原始表述,如"10%%以下"、"10%%-20%%"、"20%%以上"
              如果用户说"不能亏""10以内" → 10%%以下
              如果用户说"10到20""中等承受" → 10%%-20%%
              如果用户说"20以上""能承受大亏损" → 20%%以上
            - 只提取用户明确提到的参数,不猜测

            严格输出JSON:
            {
              "ageRange": "年龄段或null",
              "incomeStability": "稳定/一般/不稳定 或null",
              "investmentExperience": "投资经验或null",
              "lossTolerance": "亏损承受力或null"
            }
            """.formatted(userInput);
    }

    @Override
    protected Map<String, Object> parseExtractResult(String content) {
        Map<String, Object> result = new HashMap<>();
        try {
            String json = extractJson(content);
            var node = objectMapper.readTree(json);
            String ageRange = node.has("ageRange") && !node.get("ageRange").isNull()
                    ? node.get("ageRange").asText() : null;
            if (ageRange != null && !ageRange.isEmpty()) result.put("risk.ageRange", ageRange);
            String incomeStability = node.has("incomeStability") && !node.get("incomeStability").isNull()
                    ? node.get("incomeStability").asText() : null;
            if (incomeStability != null && !incomeStability.isEmpty()) result.put("risk.incomeStability", incomeStability);
            String investmentExperience = node.has("investmentExperience") && !node.get("investmentExperience").isNull()
                    ? node.get("investmentExperience").asText() : null;
            if (investmentExperience != null && !investmentExperience.isEmpty()) result.put("risk.investmentExperience", investmentExperience);
            String lossTolerance = node.has("lossTolerance") && !node.get("lossTolerance").isNull()
                    ? node.get("lossTolerance").asText() : null;
            if (lossTolerance != null && !lossTolerance.isEmpty()) result.put("risk.lossTolerance", lossTolerance);
        } catch (Exception e) {
            log.warn("[RiskAssessmentGraph] Failed to parse extract result: {}", content, e);
        }
        return result;
    }
}
