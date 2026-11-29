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
                long startedNanos = System.nanoTime();
                String outcome = "error";
                try {
                    if (fixture != null) {
                        var products = fixture.products().stream().map(BankWorkflowComponents::fixtureRow).toList();
                        outcome = "success";
                        return Map.of("errCode", 0, "data", Map.of("status", "COMPLETED", "recommendations", products));
                    }
                    Map<String, Object> result = sharedRecommendations == null
                            ? SharedProductRecommendationClient.unavailable("SHARED_PRODUCT_SOURCE_NOT_CONFIGURED")
                            : sharedRecommendations.recommend(inputs);
                    outcome = isErrorEnvelope(result, "UNAVAILABLE") ? "error" : "success";
                    return result;
                } finally {
                    long elapsedNanos = Math.max(0L, System.nanoTime() - startedNanos);
                    WorkflowLifecycleMeters meters = WorkflowLifecycleMeters.activeOrNoop();
                    meters.recordToolExecution(BankTools.WEALTH_RECOMMEND, outcome);
                    meters.recordExternalDependency("bank_core", outcome, elapsedNanos);
                }
            });
        }
        if (BankTools.TRANSFER.equals(toolName)) {
            Tool upstream = BankTools.transfer();
            return new LocalFunction(upstream.getCard(), inputs -> {
                long startedNanos = System.nanoTime();
                String outcome = "error";
                try {
                    Object result = invokeTool(upstream, inputs);
                    outcome = isErrorEnvelope(result, "FAILED") ? "error" : "success";
                    return result;
                } finally {
                    long elapsedNanos = Math.max(0L, System.nanoTime() - startedNanos);
                    WorkflowLifecycleMeters meters = WorkflowLifecycleMeters.activeOrNoop();
                    meters.recordToolExecution(BankTools.TRANSFER, outcome);
                    meters.recordExternalDependency("bank_core", outcome, elapsedNanos);
                }
            });
        }
        if (BankTools.WEALTH_PURCHASE.equals(toolName)) {
            // 账户/幂等键作为可选执行参数由 adapter 包装层声明；见 BankWorkflowPurchaseTool。
            return BankWorkflowPurchaseTool.extended();
        }
        return null;
    }

    private static Object invokeTool(Tool upstream, Map<String, Object> inputs) {
        try {
            return upstream.invoke(inputs);
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("WORKFLOW_TOOL_EXECUTION_FAILED", failure);
        }
    }

    static boolean isErrorEnvelope(Object result, String failedStatus) {
        if (result == null) {
            return true;
        }
        if (result instanceof Map<?, ?> map) {
            if (map.get("errCode") instanceof Number code && code.intValue() != 0) {
                return true;
            }
            Object payload = map.get("data") instanceof Map<?, ?> data ? data : map;
            if (payload instanceof Map<?, ?> body) {
                Object status = body.get("status");
                return failedStatus.equals(status) || "ERROR".equals(status);
            }
        }
        return false;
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
