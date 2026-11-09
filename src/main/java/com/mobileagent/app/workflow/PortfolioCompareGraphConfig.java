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
import static com.mobileagent.app.execution.CancellableNode.node_async;

/**
 * 产品对比Graph配置 - 结构化多维度对比
 *
 * 节点流程:
 * START → extractParams → paramRouter → askProduct1 (interruptBefore)
 *                                    ↘ askProduct2 (interruptBefore)
 *                                    ↘ executePortfolioCompare → END
 *                                    ↘ cancelExecution → END (_cancelSignal)
 * askProduct1/askProduct2 → paramRouter (循环)
 */
@Slf4j
@Configuration
public class PortfolioCompareGraphConfig extends AbstractGraphConfig {

    private final BankingPort mockBankingService;
    private final SubGraphRegistry subGraphRegistry;

    public PortfolioCompareGraphConfig(@Qualifier("paramExtractChatModel") ChatModel chatModel,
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
        return "PortfolioCompareGraph";
    }

    @Override
    protected String getCancelDetectionContext() {
        return "正在向用户询问要对比的产品";
    }

    @Override
    protected List<String> getCancelKeywords() {
        List<String> keywords = new ArrayList<>(super.getCancelKeywords());
        keywords.addAll(List.of("不比较了", "取消对比"));
        return keywords;
    }

    @Override
    protected void registerCustomKeys(Map<String, KeyStrategy> strategies) {
        strategies.put("compare.product1", new ReplaceStrategy());
        strategies.put("compare.product2", new ReplaceStrategy());
    }

    @Bean("portfolioCompareGraph")
    public CompiledGraph portfolioCompareGraph() throws GraphStateException {
        Map<String, String> paramEdges = new HashMap<>(Map.of(
                "ASK_PRODUCT1", "askProduct1",
                "ASK_PRODUCT2", "askProduct2",
                "ALL_GOOD", "executePortfolioCompare"
        ));
        addCancelEdge(paramEdges);

        StateGraph graph = new StateGraph(createKeyStrategyFactory())
                .addNode("extractParams", node_async(this::extractParamsNode))
                .addNode("paramRouter", node_async(this::paramRouterNode))
                .addNode("askProduct1", askNode("askProduct1", this::askProduct1Logic))
                .addNode("askProduct2", askNode("askProduct2", this::askProduct2Logic))
                .addNode("executePortfolioCompare", node_async(this::executePortfolioCompareNode))
                .addEdge(START, "extractParams")
                .addEdge("extractParams", "paramRouter")
                .addConditionalEdges("paramRouter", createCancelAwareRouter(), paramEdges)
                .addEdge("executePortfolioCompare", END);

        addCancelNode(graph);

        // ask节点条件路由
        addAskConditionalEdges(graph, "askProduct1");
        addAskConditionalEdges(graph, "askProduct2");

        GraphDefinitionRegistry.register(getGraphName(), graph); // 0906 P1-1：图定义快照（B-3 解法）

        CompiledGraph compiled = graph.compile(createInterruptCompileConfig());
        subGraphRegistry.bindGraph("WEALTH_PORTFOLIO_COMPARE", compiled);

        log.info("[PortfolioCompareGraph] Compiled successfully with interruptBefore + ask→END + cancel routing");
        return compiled;
    }

    // ==================== 节点实现 ====================

    private Map<String, Object> extractParamsNode(OverAllState state) {
        Map<String, Object> cancelResult = cancelAwareExtractParams(state);
        if (cancelResult != null) return cancelResult;

        String userInput = getLatestInput(state);
        log.info("[PortfolioCompareGraph.extractParams] inputChars={}", userInput == null ? 0 : userInput.length());

        Map<String, Object> result = new HashMap<>();
        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            mergeExtractedWithoutOverwrite(result, extracted, state);
            log.info("[PortfolioCompareGraph.extractParams] extracted: {}", extracted);
        } catch (Exception e) {
            log.error("[PortfolioCompareGraph.extractParams] LLM extraction failed", e);
        }
        // 结构化身份契约：文本里带稳定代码时，按代码位置确定性覆盖模型可能抽错的名称。
        applyProductCodes(result, userInput);
        // 请求体里的结构化代码列表优先级最高：前端「对比这几款」按钮直接下发。
        applyRequestProductCodes(result, state);
        return result;
    }

    /**
     * 消费请求体 {@code productCodes} 数组（最多两款，超出取前两款）。
     *
     * <p>这是产品代码契约的权威输入：即便自然语言里没有代码，也按请求代码确定产品身份。
     */
    private void applyRequestProductCodes(Map<String, Object> result, OverAllState state) {
        List<String> codes = requestProductCodes(state);
        if (codes.isEmpty()) {
            return;
        }
        List<com.mobileagent.app.mock.ProductCatalog.Product> resolved = new ArrayList<>();
        for (String code : codes) {
            com.mobileagent.app.mock.ProductCatalog.find(code)
                    .filter(p -> resolved.stream().noneMatch(r -> r.code().equals(p.code())))
                    .ifPresent(resolved::add);
            if (resolved.size() >= 2) break;
        }
        if (resolved.isEmpty()) {
            return;
        }
        result.put("compare.product1", resolved.get(0).name());
        if (resolved.size() >= 2) {
            result.put("compare.product2", resolved.get(1).name());
        }
    }

    /** 从图状态读取 {@code turn.productCodes}；数组或逗号串都接受。 */
    static List<String> requestProductCodes(OverAllState state) {
        if (state == null) return List.of();
        Object raw = state.value("turn.productCodes").orElse(null);
        List<String> codes = new ArrayList<>();
        if (raw instanceof java.util.Collection<?> collection) {
            for (Object item : collection) {
                if (item instanceof String s && !s.isBlank()) codes.add(s.trim());
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String part : s.split(",")) {
                if (!part.isBlank()) codes.add(part.trim());
            }
        }
        return codes;
    }

    /**
     * 从用户输入按出现顺序抽取目录产品代码，并以此确定 product1/product2。
     *
     * <p>这是产品代码契约的后端消费点：卡片发送「可读名称（稳定代码）」，
     * 后端不再只靠模型从自然语言里抽名称，而是用代码精确落到目录条目。
     */
    private void applyProductCodes(Map<String, Object> result, String userInput) {
        List<com.mobileagent.app.mock.ProductCatalog.Product> ordered = productsByCodeInText(userInput);
        if (!ordered.isEmpty()) {
            result.put("compare.product1", ordered.get(0).name());
        }
        if (ordered.size() >= 2) {
            result.put("compare.product2", ordered.get(1).name());
        }
    }

    private record CodeHit(int index, com.mobileagent.app.mock.ProductCatalog.Product product) {}

    /** 按出现下标排序、去重的目录产品命中；仅做代码边界匹配，不做名称模糊匹配。 */
    static List<com.mobileagent.app.mock.ProductCatalog.Product> productsByCodeInText(String text) {
        List<CodeHit> hits = new ArrayList<>();
        for (com.mobileagent.app.mock.ProductCatalog.Product product
                : com.mobileagent.app.mock.ProductCatalog.all()) {
            int idx = indexOfCodeToken(text, product.code());
            if (idx >= 0) {
                hits.add(new CodeHit(idx, product));
            }
        }
        // 同一位置优先长代码：避免 "HTF-WJ" 同时命中前缀 "HTF" 造成身份漂移。
        hits.sort(java.util.Comparator.comparingInt(CodeHit::index)
                .thenComparing((a, b) -> b.product().code().length() - a.product().code().length()));
        List<CodeHit> accepted = new ArrayList<>();
        for (CodeHit hit : hits) {
            boolean overlaps = accepted.stream().anyMatch(a ->
                    hit.index() < a.index() + a.product().code().length()
                            && a.index() < hit.index() + hit.product().code().length());
            if (!overlaps) {
                accepted.add(hit);
            }
        }
        List<com.mobileagent.app.mock.ProductCatalog.Product> ordered = new ArrayList<>();
        for (CodeHit hit : accepted) {
            if (ordered.stream().noneMatch(p -> p.code().equals(hit.product().code()))) {
                ordered.add(hit.product());
            }
        }
        return ordered;
    }

    private static int indexOfCodeToken(String text, String code) {
        if (text == null || code == null || code.isEmpty()) {
            return -1;
        }
        int from = 0;
        while (true) {
            int idx = text.indexOf(code, from);
            if (idx < 0) {
                return -1;
            }
            int end = idx + code.length();
            boolean leftOk = idx == 0 || !Character.isLetterOrDigit(text.charAt(idx - 1));
            boolean rightOk = end >= text.length() || !Character.isLetterOrDigit(text.charAt(end));
            if (leftOk && rightOk) {
                return idx;
            }
            from = idx + 1;
        }
    }

    private Map<String, Object> paramRouterNode(OverAllState state) {
        Map<String, Object> cancelResult = cancelAwareParamRouter(state);
        if (cancelResult != null) return cancelResult;

        String product1 = getStringValue(state, "compare.product1");
        String product2 = getStringValue(state, "compare.product2");

        Map<String, Object> result = new HashMap<>();
        if (product1 == null || product1.isEmpty()) {
            result.put("_question", "请问您想对比的第一个产品是什么？");
            result.put("_paramName", "ASK_PRODUCT1");
            log.info("[PortfolioCompareGraph.paramRouter] Missing product1 → ASK_PRODUCT1");
        } else if (product2 == null || product2.isEmpty()) {
            result.put("_question", "请问您想对比的第二个产品是什么？");
            result.put("_paramName", "ASK_PRODUCT2");
            log.info("[PortfolioCompareGraph.paramRouter] Missing product2 → ASK_PRODUCT2");
        } else {
            result.put("_question", null);
            result.put("_paramName", "ALL_GOOD");
            log.info("[PortfolioCompareGraph.paramRouter] All params present → ALL_GOOD");
        }
        return result;
    }

    private Map<String, Object> askProduct1Logic(OverAllState state) {
        String userInput = getLatestInput(state);
        log.info("[PortfolioCompareGraph.askProduct1] inputChars={}", userInput == null ? 0 : userInput.length());

        Map<String, Object> result = new HashMap<>();
        if (userInput == null || userInput.isEmpty()) {
            log.info("[PortfolioCompareGraph.askProduct1] No user input, will route to END");
            return result;
        }

        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            String product1 = (String) extracted.get("compare.product1");
            if (product1 != null && !product1.isEmpty()) {
                result.put("compare.product1", product1);
                log.info("[PortfolioCompareGraph.askProduct1] Extracted product1={}", product1);
            }
            // 用户可能一次性说了两个产品
            String product2 = (String) extracted.get("compare.product2");
            if (product2 != null && !product2.isEmpty()) {
                result.put("compare.product2", product2);
                log.info("[PortfolioCompareGraph.askProduct1] Also extracted product2={}", product2);
            }
        } catch (Exception e) {
            log.error("[PortfolioCompareGraph.askProduct1] Extraction failed", e);
        }
        applyProductCodes(result, userInput);
        result.put("_latestUserInput", "");
        return result;
    }

    private Map<String, Object> askProduct2Logic(OverAllState state) {
        String userInput = getLatestInput(state);
        log.info("[PortfolioCompareGraph.askProduct2] inputChars={}", userInput == null ? 0 : userInput.length());

        Map<String, Object> result = new HashMap<>();
        if (userInput == null || userInput.isEmpty()) {
            log.info("[PortfolioCompareGraph.askProduct2] No user input, will route to END");
            return result;
        }

        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            String product2 = (String) extracted.get("compare.product2");
            if (product2 != null && !product2.isEmpty()) {
                result.put("compare.product2", product2);
                log.info("[PortfolioCompareGraph.askProduct2] Extracted product2={}", product2);
            }
            String product1 = (String) extracted.get("compare.product1");
            if (product1 != null && !product1.isEmpty()) {
                result.put("compare.product1", product1);
                log.info("[PortfolioCompareGraph.askProduct2] Also extracted product1={}", product1);
            }
        } catch (Exception e) {
            log.error("[PortfolioCompareGraph.askProduct2] Extraction failed", e);
        }
        applyProductCodes(result, userInput);
        result.put("_latestUserInput", "");
        return result;
    }

    private Map<String, Object> executePortfolioCompareNode(OverAllState state) {
        String product1 = getStringValue(state, "compare.product1");
        String product2 = getStringValue(state, "compare.product2");

        log.info("[PortfolioCompareGraph.executePortfolioCompare] product1={}, product2={}", product1, product2);

        MockBankingService.PortfolioCompareResult compareResult = mockBankingService.portfolioCompare(product1, product2);

        Map<String, Object> result = new HashMap<>();
        result.put("_outputContent", compareResult.message());
        result.put("_outputType", "TEXT");
        result.put("_isFinal", true);
        result.put("_summaryContent", compareResult.summary());
        return result;
    }

    // ==================== SubAgent数据快照 ====================

    @Override
    protected Map<String, Object> extractSubAgentDataSnapshot(OverAllState state) {
        Map<String, Object> data = new HashMap<>();
        String product1 = getStringValue(state, "compare.product1");
        if (product1 != null && !product1.isEmpty()) data.put("product1", product1);
        String product2 = getStringValue(state, "compare.product2");
        if (product2 != null && !product2.isEmpty()) data.put("product2", product2);
        return data;
    }

    // ==================== PortfolioCompare特有方法 ====================

    @Override
    protected String buildExtractPrompt(String userInput) {
        if (com.mobileagent.app.i18n.AppLocale.isEnglish(com.mobileagent.app.i18n.TurnContext.locale()))
            return com.mobileagent.app.i18n.PromptTemplateResolver.resolve("extract-compare", "en-US")
                    .replace("{user_input}", userInput == null ? "" : userInput);
        return """
            你是一个银行理财产品对比参数提取器。从用户输入中提取要对比的产品名称。

            用户输入: %s

            提取规则:
            - product1: 第一个产品名称,保留用户的原始表述
              常见产品: 稳利宝、汇添富、天天利、安心宝、科技成长基金、新能源进取基金、稳利宝稳健版、优选理财组合A
            - product2: 第二个产品名称,保留用户的原始表述
            - 如果用户只提到了一个产品,则product2为null
            - 如果用户用"和""与""对比""比较"等连接词提到了两个产品,分别提取
              · "稳利宝和汇添富" → product1="稳利宝", product2="汇添富"
              · "对比天天利和安心宝" → product1="天天利", product2="安心宝"
            - 只提取用户明确提到的产品名称,不猜测

            严格输出JSON:
            {
              "product1": "第一个产品名称或null",
              "product2": "第二个产品名称或null"
            }
            """.formatted(userInput);
    }

    @Override
    protected Map<String, Object> parseExtractResult(String content) {
        Map<String, Object> result = new HashMap<>();
        try {
            String json = extractJson(content);
            var node = objectMapper.readTree(json);
            String product1 = node.has("product1") && !node.get("product1").isNull()
                    ? node.get("product1").asText() : null;
            if (product1 != null && !product1.isEmpty()) result.put("compare.product1", product1);
            String product2 = node.has("product2") && !node.get("product2").isNull()
                    ? node.get("product2").asText() : null;
            if (product2 != null && !product2.isEmpty()) result.put("compare.product2", product2);
        } catch (Exception e) {
            log.warn("[PortfolioCompareGraph] Failed to parse extract result: {}", content, e);
        }
        return result;
    }
}
