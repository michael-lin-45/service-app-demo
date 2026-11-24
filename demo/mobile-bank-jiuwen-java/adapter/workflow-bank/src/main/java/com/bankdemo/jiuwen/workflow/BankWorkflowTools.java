/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.example.bankintent.agent.BankTools;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * adapter 侧唯一的工具绑定入口：账户和推荐数据读取绑定到共享事实源，其余继续使用 upstream 工具。
 * 生产入口（{@link WorkflowBankChatController}）与测试编译同一份绑定，避免「测试走 upstream、
 * 生产走 DB」两套口径。
 */
final class BankWorkflowTools {

    private BankWorkflowTools() { }

    /** @return 计划节点声明的工具名对应的工具实现；未知工具名返回 {@code null}（由编译器报错）。 */
    static Tool resolve(String toolName) {
        return resolve(toolName, null);
    }

    static Tool resolve(String toolName, SharedProductRecommendationClient sharedRecommendations) {
        if (BankTools.BALANCE.equals(toolName)) {
            return BankWorkflowBalanceTool.dbBacked();
        }
        if (BankTools.WEALTH_RECOMMEND.equals(toolName)) {
            var fixture = P10BusinessFixture.current();
            return new LocalFunction(recommendationCard(), inputs -> {
                if (fixture != null) {
                    var products = fixture.products().stream().map(BankWorkflowComponents::fixtureRow).toList();
                    return Map.of("errCode", 0, "data", Map.of("status", "COMPLETED", "recommendations", products));
                }
                return sharedRecommendations == null
                        ? SharedProductRecommendationClient.unavailable("SHARED_PRODUCT_SOURCE_NOT_CONFIGURED")
                        : sharedRecommendations.recommend(inputs);
            });
        }
        if (BankTools.TRANSFER.equals(toolName)) {
            return BankTools.transfer();
        }
        if (BankTools.WEALTH_PURCHASE.equals(toolName)) {
            // 账户/幂等键作为可选执行参数由 adapter 包装层声明；见 BankWorkflowPurchaseTool。
            return BankWorkflowPurchaseTool.extended();
        }
        return null;
    }

    private static ToolCard recommendationCard() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("query", Map.of("type", "string", "description", "完整理财推荐需求"));
        properties.put("risk", Map.of("type", "string", "description", "风险偏好；缺省按 Spring 业务合同处理"));
        properties.put("productType", Map.of("type", "string", "description", "可选产品类型"));
        properties.put("focusArea", Map.of("type", "string", "description", "可选投资方向"));
        Map<String, Object> inputParams = new LinkedHashMap<>();
        inputParams.put("type", "object");
        inputParams.put("properties", properties);
        inputParams.put("required", List.of("query"));
        inputParams.put("additionalProperties", false);
        return ToolCard.builder().id(BankTools.WEALTH_RECOMMEND).name(BankTools.WEALTH_RECOMMEND)
                .description("从共享 Spring AI 理财目录按查询条件返回只读推荐")
                .inputParams(inputParams).build();
    }
}
