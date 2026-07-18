package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.memory.SubGraphCheckpointSaverConfig;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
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
 *   <li>WealthRecommend: 严格参数 — riskLevel 必填，逐一追问，ReactAgent 智能推荐</li>
 * </ul>
 *
 * <h3>参数策略</h3>
 * <ul>
 *   <li>riskLevel: 可选，默认"稳健"</li>
 *   <li>focusArea: 可选，默认"全部"</li>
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
    private static final String KEY_FOCUS = "wealthFilter_focusArea";

    private final MockBankingService mockBankingService;
    private final SubGraphRegistry subGraphRegistry;

    public WealthFilterGraphConfig(@Qualifier("paramExtractChatModel") ChatModel chatModel,
                                       SubGraphCheckpointSaverConfig.SubGraphCheckpointSaverFactory subGraphCheckpointSaverFactory,
                                       MockBankingService mockBankingService,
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

        CompiledGraph compiled = graph.compile(createInterruptCompileConfig());
        subGraphRegistry.bindGraph("WEALTH_FILTER", compiled);

        log.info("[WealthFilterGraph] Compiled successfully — loose params, single askClarify");
        return compiled;
    }

    // ==================== 节点实现 ====================

    private Map<String, Object> extractParamsNode(OverAllState state) {
        Map<String, Object> cancelResult = cancelAwareExtractParams(state);
        if (cancelResult != null) return cancelResult;

        String userInput = getLatestInput(state);
        log.info("[WealthFilterGraph.extractParams] userInput={}", userInput);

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
        String focusArea = getStringValue(state, KEY_FOCUS);

        boolean hasAnyParam = (riskLevel != null && !riskLevel.isEmpty())
                           || (focusArea != null && !focusArea.isEmpty());

        Map<String, Object> result = new HashMap<>();
        if (hasAnyParam) {
            result.put("_question", null);
            result.put("_paramName", "ALL_GOOD");
            log.info("[WealthFilterGraph.paramRouter] Has params (riskLevel={}, focusArea={}) → ALL_GOOD", riskLevel, focusArea);
        } else {
            result.put("_question", "您想了解哪方面的理财产品？可以说说您的风险偏好或关注的行业领域");
            result.put("_paramName", "ASK_CLARIFY");
            log.info("[WealthFilterGraph.paramRouter] No params at all → ASK_CLARIFY");
        }
        return result;
    }

    /** askClarify — 宽松追问，用户有任何倾向即可 */
    private Map<String, Object> askClarifyLogic(OverAllState state) {
        String userInput = getLatestInput(state);
        log.info("[WealthFilterGraph.askClarify] userInput={}", userInput);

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
        String focusArea = getStringValue(state, KEY_FOCUS);

        // 默认值填充
        if (riskLevel == null || riskLevel.isEmpty()) riskLevel = "稳健";
        if (focusArea == null || focusArea.isEmpty()) focusArea = "全部";

        log.info("[WealthFilterGraph.executeWealthFilter] riskLevel={}, focusArea={}", riskLevel, focusArea);

        MockBankingService.WealthFilterResult filterResult = mockBankingService.wealthFilter(riskLevel, focusArea);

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
        String focusArea = getStringValue(state, KEY_FOCUS);
        if (focusArea != null && !focusArea.isEmpty()) data.put("focusArea", focusArea);
        return data;
    }

    // ==================== 参数提取 prompt + 解析 ====================

    @Override
    protected String buildExtractPrompt(String userInput) {
        return """
            你是一个银行理财筛选参数提取器。从用户输入中提取筛选相关参数。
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
            - focusArea: 关注领域,只能为"科技"、"能源"、"汽车"、"银行"、"工业"、"饮食"、"娱乐"、"全部"之一
              如果用户说"互联网"、"AI"、"芯片"等 → 科技
              如果用户说"新能源"、"光伏"、"电力"等 → 能源
              如果用户说"车企"、"造车"、"电动车"等 → 汽车
              如果用户说"金融"、"银行股"等 → 银行
              如果用户说"制造"、"工厂"等 → 工业
              如果用户说"食品"、"餐饮"、"消费"等 → 饮食
              如果用户说"影视"、"游戏"、"传媒"等 → 娱乐
              如果用户说"未指定"、"随便"、"都行"、"不限"、"无所谓" → 全部
              如果用户没提关注领域 → null(不要猜测)
            - 只提取用户明确提到的参数,不猜测

            严格输出JSON:
            {
              "riskLevel": "风险偏好(激进/稳健/保守)或null",
              "focusArea": "关注领域(科技/能源/汽车/银行/工业/饮食/娱乐/全部)或null"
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

    private String normalizeFocusArea(String input) {
        if (input == null) return null;
        String validAreas = "科技,能源,汽车,银行,工业,饮食,娱乐,全部";
        for (String area : validAreas.split(",")) {
            if (input.equals(area)) return area;
        }
        if (input.contains("互联") || input.contains("AI") || input.contains("芯片") || input.contains("半导体")) return "科技";
        if (input.contains("新能源") || input.contains("光伏") || input.contains("电力")) return "能源";
        if (input.contains("车") || input.contains("电动")) return "汽车";
        if (input.contains("金融") || input.contains("银行股")) return "银行";
        if (input.contains("制造") || input.contains("工厂")) return "工业";
        if (input.contains("食品") || input.contains("餐饮") || input.contains("消费")) return "饮食";
        if (input.contains("影视") || input.contains("游戏") || input.contains("传媒")) return "娱乐";
        if (input.contains("未指定") || input.contains("随便") || input.contains("都行")
                || input.contains("不限") || input.contains("无所谓") || input.contains("都可以")) return "全部";
        return null;
    }
}
