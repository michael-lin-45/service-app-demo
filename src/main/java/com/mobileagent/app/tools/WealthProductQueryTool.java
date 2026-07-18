package com.mobileagent.app.tools;

import com.mobileagent.app.mock.MockBankingService;
import lombok.extern.slf4j.Slf4j;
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
 *   <li>描述: 按风险偏好和关注领域查询理财产品列表</li>
 *   <li>参数: riskLevel(激进/稳健/保守, 必需), focusArea(科技/能源/汽车/银行/工业/饮食/娱乐/全部, 可选)</li>
 * </ul>
 */
@Slf4j
public class WealthProductQueryTool implements ToolCallback {

    private static final String TOOL_NAME = "query_products";
    private static final String TOOL_DESCRIPTION =
        "按风险偏好和关注领域查询理财产品列表。参数：riskLevel(激进/稳健/保守), focusArea(科技/能源/汽车/银行/工业/饮食/娱乐/全部, 可选)";

    private static final String INPUT_SCHEMA = """
        {
          "type": "object",
          "properties": {
            "riskLevel": {
              "type": "string",
              "description": "风险偏好: 激进/稳健/保守",
              "enum": ["激进", "稳健", "保守"]
            },
            "focusArea": {
              "type": "string",
              "description": "关注领域: 科技/能源/汽车/银行/工业/饮食/娱乐/全部 (可选)",
              "enum": ["科技", "能源", "汽车", "银行", "工业", "饮食", "娱乐", "全部"]
            }
          },
          "required": ["riskLevel"]
        }
        """;

    private final MockBankingService mockBankingService;
    private final ToolDefinition toolDefinition;

    public WealthProductQueryTool(MockBankingService mockBankingService) {
        this.mockBankingService = mockBankingService;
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
            String riskLevel = null;
            String focusArea = null;

            if (toolInput != null && !toolInput.isEmpty()) {
                if (toolInput.trim().startsWith("{")) {
                    try {
                        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                        var node = mapper.readTree(toolInput);
                        if (node.has("riskLevel") && !node.get("riskLevel").isNull()) {
                            riskLevel = node.get("riskLevel").asText();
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

            log.info("[WealthProductQueryTool] Querying: riskLevel={}, focusArea={}", riskLevel, focusArea);
            MockBankingService.WealthFilterResult result = mockBankingService.wealthFilter(riskLevel, focusArea);
            log.info("[WealthProductQueryTool] Result: riskLevel={}, focusArea={}",
                result.riskLevel(), result.focusArea());
            return result.message();
        } catch (Exception e) {
            log.error("[WealthProductQueryTool] call() failed", e);
            return "工具调用失败: " + e.getMessage();
        }
    }

    @Override
    public String toString() {
        return "WealthProductQueryTool{name='" + TOOL_NAME + "'}";
    }
}
