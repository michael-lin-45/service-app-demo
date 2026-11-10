/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.example.bankintent.agent.BankTools;
import java.util.Map;

/**
 * adapter 侧唯一的工具绑定入口：账户查询替换为共享库实现，其余继续使用 upstream 工具。
 * 生产入口（{@link WorkflowBankChatController}）与测试编译同一份绑定，避免「测试走 upstream、
 * 生产走 DB」两套口径。
 */
final class BankWorkflowTools {

    private BankWorkflowTools() { }

    /** @return 计划节点声明的工具名对应的工具实现；未知工具名返回 {@code null}（由编译器报错）。 */
    static Tool resolve(String toolName) {
        if (BankTools.BALANCE.equals(toolName)) {
            return BankWorkflowBalanceTool.dbBacked();
        }
        if (BankTools.WEALTH_RECOMMEND.equals(toolName)) {
            Tool upstream = BankTools.wealthRecommendation();
            var fixture = P10BusinessFixture.current();
            if (fixture == null) {
                return upstream;
            }
            var products = fixture.products().stream().map(BankWorkflowComponents::fixtureRow).toList();
            return new LocalFunction(upstream.getCard(), inputs -> Map.of("errCode", 0, "data",
                    Map.of("status", "COMPLETED", "recommendations", products)));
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
}
