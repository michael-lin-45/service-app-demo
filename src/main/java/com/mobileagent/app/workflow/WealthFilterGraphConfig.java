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
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;

/**
 * 理财筛选Graph配置 — 按条件筛选理财产品列表
 *
 * <p>与 {@link WealthRecommendGraphConfig} 的区别：
 * <ul>
 *   <li>WealthFilter: 宽松参数 — 有任何筛选意图即可，缺参不逐一追问，完全没有意图才追问一句</li>
 *   <li>WealthRecommend: 严格参数 — riskLevel/investGoal 必填，逐一追问，ReactAgent 智能推荐</li>
 * </ul>
 *
 * <h3>参数策略（三层筛选）</h3>
 * <ul>
 *   <li>riskLevel: 可选，默认"稳健"</li>
 *   <li>productType: 可选(理财/基金/股票/保险/黄金)，默认"全部"</li>
 *   <li>focusArea: 可选(新能源/科技/石油/餐饮/...)，默认"全部"</li>
 *   <li>至少有一个筛选意图 → 直接执行</li>
 *   <li>完全没有筛选意图 → askClarify 追问一句</li>
 * </ul>
 *
 * <h3>节点流程</h3>
 * <pre>
 * START → extractParams → paramRouter → askClarify (interruptBefore, 仅当完全无参数时)
 *                                       ↘ executeWealthFilter → END
 *                                       ↘ cancelExecution → END
 * askClarify → paramRouter (循环)
 * </pre>
 */
@Slf4j
@Configuration
public class WealthFilterGraphConfig extends AbstractGraphConfig {

    private static final String KEY_RISK = "wealthFilter_riskLevel";
    private static final String KEY_PRODUCT_TYPE = "wealthFilter_productType";
    private static final String KEY_FOCUS = "wealthFilter_focusArea";

    private final BankingPort mockBankingService;
    private final SubGraphRegistry subGraphRegistry;

    public WealthFilterGraphConfig(@Qualifier("paramExtractChatModel") ChatModel chatModel,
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
        return "WealthFilterGraph";
    }

    @Override
    protected String getCancelDetectionContext() {
        return "正在向用户询问理财筛选偏好";
    }

    @Override
    protected List<String> getCancelKeywords() {
        List<String> keywords = new ArrayList<>(super.getCancelKeywords());
        keywords.addAll(List.of("不想筛选了", "取消筛选", "不用看了"));
        return keywords;
    }

    @Override
    protected void registerCustomKeys(Map<String, KeyStrategy> strategies) {
        strategies.put(KEY_RISK, new ReplaceStrategy());
        strategies.put(KEY_PRODUCT_TYPE, new ReplaceStrategy());
        strategies.put(KEY_FOCUS, new ReplaceStrategy());
    }

    @Bean("wealthFilterGraph")
    public CompiledGraph wealthFilterGraph() throws GraphStateException {
        Map<String, String> paramEdges = new HashMap<>(Map.of(
                "ASK_CLARIFY", "askClarify",
                "ALL_GOOD", "executeWealthFilter"
        ));
        addCancelEdge(paramEdges);

        StateGraph graph = new StateGraph(createKeyStrategyFactory())
                .addNode("extractParams", node_async(this::extractParamsNode))
                .addNode("paramRouter", node_async(this::paramRouterNode))
                .addNode("askClarify", askNode("askClarify", this::askClarifyLogic))
                .addNode("executeWealthFilter", node_async(this::executeWealthFilterNode))
                .addEdge(START, "extractParams")
                .addEdge("extractParams", "paramRouter")
                .addConditionalEdges("paramRouter", createCancelAwareRouter(), paramEdges)
                .addEdge("executeWealthFilter", END);

        addCancelNode(graph);

        // askClarify 条件路由: 有输入→回到paramRouter, 无→END
        addAskConditionalEdges(graph, "askClarify");

        GraphDefinitionRegistry.register(getGraphName(), graph); // 0906 P1-1：图定义快照（B-3 解法）

        CompiledGraph compiled = graph.compile(createInterruptCompileConfig());
        subGraphRegistry.bindGraph("WEALTH_FILTER", compiled);

        log.info("[WealthFilterGraph] Compiled successfully — loose params (riskLevel + productType + focusArea)");
        return compiled;
    }

    // ==================== 节点实现 ====================

    private Map<String, Object> extractParamsNode(OverAllState state) {
        Map<String, Object> cancelResult = cancelAwareExtractParams(state);
        if (cancelResult != null) return cancelResult;

        String userInput = getLatestInput(state);
        log.info("[WealthFilterGraph.extractParams] inputChars={}", userInput == null ? 0 : userInput.length());

        Map<String, Object> result = new HashMap<>();
        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            mergeExtractedWithoutOverwrite(result, extracted, state);
            log.info("[WealthFilterGraph.extractParams] extracted: {}", extracted);
        } catch (Exception e) {
            log.error("[WealthFilterGraph.extractParams] LLM extraction failed", e);
        }
        return result;
    }

    /**
     * 宽松 paramRouter — 至少有一个参数即可执行，完全没有才追问
     */
    private Map<String, Object> paramRouterNode(OverAllState state) {
        Map<String, Object> cancelResult = cancelAwareParamRouter(state);
        if (cancelResult != null) return cancelResult;

        String riskLevel = getStringValue(state, KEY_RISK);
        String productType = getStringValue(state, KEY_PRODUCT_TYPE);
        String focusArea = getStringValue(state, KEY_FOCUS);

        boolean hasAnyParam = (riskLevel != null && !riskLevel.isEmpty())
                           || (productType != null && !productType.isEmpty())
                           || (focusArea != null && !focusArea.isEmpty());

        Map<String, Object> result = new HashMap<>();
        if (hasAnyParam) {
            result.put("_question", null);
            result.put("_paramName", "ALL_GOOD");
            log.info("[WealthFilterGraph.paramRouter] Has params (riskLevel={}, productType={}, focusArea={}) → ALL_GOOD",
                riskLevel, productType, focusArea);
        } else {
            result.put("_question", "您想了解哪方面的产品？可以说说您的风险偏好、想看的类型（理财/基金/股票/保险/黄金）或投资方向");
            result.put("_paramName", "ASK_CLARIFY");
            log.info("[WealthFilterGraph.paramRouter] No params at all → ASK_CLARIFY");
        }
        return result;
    }

    /** askClarify — 宽松追问，用户有任何倾向即可 */
    private Map<String, Object> askClarifyLogic(OverAllState state) {
        String userInput = getLatestInput(state);
        log.info("[WealthFilterGraph.askClarify] inputChars={}", userInput == null ? 0 : userInput.length());

        Map<String, Object> result = new HashMap<>();
        if (userInput == null || userInput.isEmpty()) {
            return result;
        }

        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            String riskLevel = (String) extracted.get(KEY_RISK);
            if (riskLevel != null && !riskLevel.isEmpty()) {
                result.put(KEY_RISK, riskLevel);
                log.info("[WealthFilterGraph.askClarify] Extracted riskLevel={}", riskLevel);
            }
            String productType = (String) extracted.get(KEY_PRODUCT_TYPE);
            if (productType != null && !productType.isEmpty()) {
                result.put(KEY_PRODUCT_TYPE, productType);
                log.info("[WealthFilterGraph.askClarify] Extracted productType={}", productType);
            }
            String focusArea = (String) extracted.get(KEY_FOCUS);
            if (focusArea != null && !focusArea.isEmpty()) {
                result.put(KEY_FOCUS, focusArea);
                log.info("[WealthFilterGraph.askClarify] Extracted focusArea={}", focusArea);
            }
        } catch (Exception e) {
            log.error("[WealthFilterGraph.askClarify] Extraction failed", e);
        }
        result.put("_latestUserInput", "");
        return result;
    }

    /** 执行筛选 — 使用默认值填充缺失参数 */
    private Map<String, Object> executeWealthFilterNode(OverAllState state) {
        String riskLevel = getStringValue(state, KEY_RISK);
        String productType = getStringValue(state, KEY_PRODUCT_TYPE);
        String focusArea = getStringValue(state, KEY_FOCUS);

        // 默认值填充
        if (riskLevel == null || riskLevel.isEmpty()) riskLevel = "稳健";
        if (productType == null || productType.isEmpty()) productType = "全部";
        if (focusArea == null || focusArea.isEmpty()) focusArea = "全部";

        log.info("[WealthFilterGraph.executeWealthFilter] riskLevel={}, productType={}, focusArea={}",
            riskLevel, productType, focusArea);

        MockBankingService.WealthFilterResult filterResult =
            mockBankingService.wealthFilter(riskLevel, productType, focusArea);

        Map<String, Object> result = new HashMap<>();
        result.put("_outputContent", filterResult.message());
        result.put("_outputType", "TEXT");
        result.put("_isFinal", true);
        result.put("_summaryContent", filterResult.summary());
        return result;
    }

    // ==================== SubAgent数据快照 ====================

    @Override
    protected Map<String, Object> extractSubAgentDataSnapshot(OverAllState state) {
        Map<String, Object> data = new HashMap<>();
        String riskLevel = getStringValue(state, KEY_RISK);
        if (riskLevel != null && !riskLevel.isEmpty()) data.put("riskLevel", riskLevel);
        String productType = getStringValue(state, KEY_PRODUCT_TYPE);
        if (productType != null && !productType.isEmpty()) data.put("productType", productType);
        String focusArea = getStringValue(state, KEY_FOCUS);
        if (focusArea != null && !focusArea.isEmpty()) data.put("focusArea", focusArea);
        return data;
    }

    // ==================== 参数提取 prompt + 解析 ====================

    @Override
    protected String buildExtractPrompt(String userInput) {
        return """
            你是一个银行理财产品筛选参数提取器。从用户输入中提取筛选相关参数。
            参数是可选的——用户只要有任何筛选倾向就提取，没有的不要猜测。

            用户输入: %s

            提取规则:
            - riskLevel: 风险偏好,只能为"激进"、"稳健"、"保守"之一
              如果用户说"高风险"、"进取"等 → 激进
              如果用户说"低风险"、"安全"等 → 保守
              如果用户说"中等"、"平衡"等 → 稳健
              如果用户说"风险不太高"、"偏保守"等模糊表达 → 保守
              如果用户说"收益还行"、"别太冒险"等 → 稳健
              如果用户没提风险偏好 → null(不要猜测)
            - productType: 产品类型,只能为"理财"、"基金"、"股票"、"保险"、"黄金"之一
              如果用户说"理财产品"、"固收"、"存款产品"等 → 理财
              如果用户说"基金"、"公募"、"指数基金"等 → 基金
              如果用户说"股票"、"A股"、"炒股"等 → 股票
              如果用户说"保险"、"年金"、"重疾"等 → 保险
              如果用户说"黄金"、"金条"、"积存金"等 → 黄金
              如果用户没提产品类型 → null(不要猜测)
            - focusArea: 投资方向/行业,只能为"新能源"、"科技"、"石油"、"餐饮"、"医疗"、"消费"、"全部"之一
              如果用户说"光伏"、"电动车"、"碳中和"等 → 新能源
              如果用户说"互联网"、"AI"、"芯片"、"半导体"等 → 科技
              如果用户说"石油"、"原油"、"石化"等 → 石油
              如果用户说"餐饮"、"食品"、"外卖"等 → 餐饮
              如果用户说"医药"、"医疗"、"生物"等 → 医疗
              如果用户说"消费"、"零售"、"品牌"等 → 消费
              如果用户说"未指定"、"随便"、"都行"、"不限"、"无所谓" → 全部
              如果用户没提投资方向 → null(不要猜测)
            - 只提取用户明确提到的参数,不猜测

            严格输出JSON:
            {
              "riskLevel": "风险偏好(激进/稳健/保守)或null",
              "productType": "产品类型(理财/基金/股票/保险/黄金)或null",
              "focusArea": "投资方向(新能源/科技/石油/餐饮/医疗/消费/全部)或null"
            }
            """.formatted(userInput);
    }

    @Override
    protected Map<String, Object> parseExtractResult(String content) {
        Map<String, Object> result = new HashMap<>();
        try {
            String json = extractJson(content);
            var node = objectMapper.readTree(json);
            String riskLevel = node.has("riskLevel") && !node.get("riskLevel").isNull()
                    ? node.get("riskLevel").asText() : null;
            if (riskLevel != null && !riskLevel.isEmpty()) {
                result.put(KEY_RISK, normalizeRiskLevel(riskLevel));
            }
            String productType = node.has("productType") && !node.get("productType").isNull()
                    ? node.get("productType").asText() : null;
            if (productType != null && !productType.isEmpty()) {
                result.put(KEY_PRODUCT_TYPE, normalizeProductType(productType));
            }
            String focusArea = node.has("focusArea") && !node.get("focusArea").isNull()
                    ? node.get("focusArea").asText() : null;
            if (focusArea != null && !focusArea.isEmpty()) {
                result.put(KEY_FOCUS, normalizeFocusArea(focusArea));
            }
        } catch (Exception e) {
            log.warn("[WealthFilterGraph] Failed to parse extract result: {}", content, e);
        }
        return result;
    }

    // ==================== 工具方法 ====================

    private String normalizeRiskLevel(String input) {
        if (input == null) return null;
        String lower = input.toLowerCase();
        if (lower.contains("激进") || lower.contains("高风险") || lower.contains("进取")) return "激进";
        if (lower.contains("保守") || lower.contains("低风险") || lower.contains("安全")
                || lower.contains("不太高") || lower.contains("别太冒险") || lower.contains("偏保守")) return "保守";
        if (lower.contains("稳健") || lower.contains("中等") || lower.contains("平衡")
                || lower.contains("还行") || lower.contains("适中")) return "稳健";
        return null;
    }

    private String normalizeProductType(String input) {
        if (input == null) return null;
        if (input.equals("理财") || input.equals("基金") || input.equals("股票")
                || input.equals("保险") || input.equals("黄金")) return input;
        if (input.contains("理财") || input.contains("固收") || input.contains("存款")) return "理财";
        if (input.contains("基金") || input.contains("公募") || input.contains("指数")) return "基金";
        if (input.contains("股票") || input.contains("A股") || input.contains("炒股")) return "股票";
        if (input.contains("保险") || input.contains("年金") || input.contains("重疾")) return "保险";
        if (input.contains("黄金") || input.contains("金条") || input.contains("积存金")) return "黄金";
        return null;
    }

    private String normalizeFocusArea(String input) {
        if (input == null) return null;
        String validAreas = "新能源,科技,石油,餐饮,医疗,消费,全部";
        for (String area : validAreas.split(",")) {
            if (input.equals(area)) return area;
        }
        if (input.contains("新能源") || input.contains("光伏") || input.contains("电动车") || input.contains("碳中和")) return "新能源";
        if (input.contains("科技") || input.contains("互联网") || input.contains("AI") || input.contains("芯片") || input.contains("半导体")) return "科技";
        if (input.contains("石油") || input.contains("原油") || input.contains("石化")) return "石油";
        if (input.contains("餐饮") || input.contains("食品") || input.contains("外卖")) return "餐饮";
        if (input.contains("医疗") || input.contains("医药") || input.contains("生物")) return "医疗";
        if (input.contains("消费") || input.contains("零售") || input.contains("品牌")) return "消费";
        if (input.contains("未指定") || input.contains("随便") || input.contains("都行")
                || input.contains("不限") || input.contains("无所谓") || input.contains("都可以")) return "全部";
        return null;
    }
}
