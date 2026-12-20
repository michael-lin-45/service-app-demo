package com.mobileagent.app.tools;

import com.mobileagent.app.banking.BankingPort;
import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.observability.WealthToolProcessFacts;
import lombok.extern.slf4j.Slf4j;
import com.mobileagent.app.observability.SpringToolExecutionMetrics;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

/**
 * 理财产品查询工具 — 供 L2 子图内 ReactAgent 调用，获取真实产品数据
 *
 * <p>无状态工具：不感知编排图状态，只负责按条件查询产品列表。
 * 任何需要产品数据的 ReactAgent（推荐、组合分析等）都可使用。
 *
 * <h3>工具信息</h3>
 * <ul>
 *   <li>工具名: query_products</li>
 *   <li>描述: 按风险偏好、产品类型和投资方向查询理财产品列表</li>
 *   <li>参数: riskLevel(激进/稳健/保守, 必需), productType(理财/基金/股票/保险/黄金, 可选), focusArea(新能源/科技/石油/餐饮/医疗/消费/全部, 可选)</li>
 * </ul>
 */
@Slf4j
public class WealthProductQueryTool implements ToolCallback {

    private static final String TOOL_NAME = "query_products";
    private static final String TOOL_DESCRIPTION =
        "按风险偏好、产品类型和投资方向查询理财产品列表。参数：riskLevel(激进/稳健/保守), productType(理财/基金/股票/保险/黄金, 可选), focusArea(新能源/科技/石油/餐饮/医疗/消费/全部, 可选)";

    private static final String INPUT_SCHEMA = """
        {
          "type": "object",
          "properties": {
            "riskLevel": {
              "type": "string",
              "description": "风险偏好: 激进/稳健/保守",
              "enum": ["激进", "稳健", "保守"]
            },
            "productType": {
              "type": "string",
              "description": "产品类型: 理财/基金/股票/保险/黄金 (可选)",
              "enum": ["理财", "基金", "股票", "保险", "黄金"]
            },
            "focusArea": {
              "type": "string",
              "description": "投资方向: 新能源/科技/石油/餐饮/医疗/消费/全部 (可选)",
              "enum": ["新能源", "科技", "石油", "餐饮", "医疗", "消费", "全部"]
            }
          },
          "required": ["riskLevel"]
        }
        """;

    private final BankingPort mockBankingService;
    private final ToolDefinition toolDefinition;
    private final boolean observeProcess;
    private final SpringToolExecutionMetrics toolMetrics;

    public WealthProductQueryTool(BankingPort mockBankingService) {
        this(mockBankingService, false);
    }

    public WealthProductQueryTool(BankingPort mockBankingService, boolean observeProcess) {
        this(mockBankingService, observeProcess, null);
    }

    protected WealthProductQueryTool(BankingPort mockBankingService, boolean observeProcess,
                                     SpringToolExecutionMetrics toolMetrics) {
        this.mockBankingService = mockBankingService;
        this.observeProcess = observeProcess;
        this.toolMetrics = toolMetrics;
        this.toolDefinition = DefaultToolDefinition.builder()
            .name(TOOL_NAME)
            .description(TOOL_DESCRIPTION)
            .inputSchema(INPUT_SCHEMA)
            .build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return toolDefinition;
    }

    @Override
    public String call(String toolInput) {
        log.info("[WealthProductQueryTool] call() input={}", toolInput);
        try {
            return query(toolInput, false).message();
        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            log.error("[WealthProductQueryTool] call() failed: errType={}", e.getClass().getSimpleName());
            return com.mobileagent.app.i18n.Messages.get("recommendation.unavailable",
                    com.mobileagent.app.i18n.TurnContext.locale());
        }
    }

    /** Same native query for specialized consumers; preserves success separately from prose. */
    protected MockBankingService.WealthFilterResult query(String toolInput) {
        return query(toolInput, true);
    }

    private MockBankingService.WealthFilterResult query(String toolInput, boolean localized) {
        String riskLevel = null;
        String productType = null;
        String focusArea = null;

        if (toolInput != null && !toolInput.isEmpty()) {
            if (toolInput.trim().startsWith("{")) {
                try {
                    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                    var node = mapper.readTree(toolInput);
                    if (node.has("riskLevel") && !node.get("riskLevel").isNull()) {
                        riskLevel = node.get("riskLevel").asText();
                    }
                    if (node.has("productType") && !node.get("productType").isNull()) {
                        productType = node.get("productType").asText();
                    }
                    if (node.has("focusArea") && !node.get("focusArea").isNull()) {
                        focusArea = node.get("focusArea").asText();
                    }
                } catch (Exception e) {
                    log.debug("[WealthProductQueryTool] JSON parse failed, using raw text as riskLevel");
                    riskLevel = toolInput;
                }
            } else {
                riskLevel = toolInput;
            }
        }

        log.info("[WealthProductQueryTool] Querying: riskLevel={}, productType={}, focusArea={}",
            riskLevel, productType, focusArea);
        var facts = WealthToolProcessFacts.start(observeProcess);
        try {
            MockBankingService.WealthFilterResult result;
            if (localized) {
                String locale = com.mobileagent.app.i18n.TurnContext.locale();
                result = facts.isRecording()
                        ? mockBankingService.wealthFilter(riskLevel, productType, focusArea, locale, facts::recordRiskBranch)
                        : mockBankingService.wealthFilter(riskLevel, productType, focusArea, locale);
            } else {
                result = facts.isRecording()
                        ? mockBankingService.wealthFilter(riskLevel, productType, focusArea, facts::recordRiskBranch)
                        : mockBankingService.wealthFilter(riskLevel, productType, focusArea);
            }
            facts.complete(result.success());
            return result;
        } catch (RuntimeException failure) {
            facts.complete(false);
            throw failure;
        } finally {
            if (toolMetrics != null) {
                toolMetrics.recordTerminal(SpringToolExecutionMetrics.Tool.PRODUCT_QUERY);
            }
            facts.close();
        }
    }

    @Override
    public String toString() {
        return "WealthProductQueryTool{name='" + TOOL_NAME + "'}";
    }
}
