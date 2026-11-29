/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.example.bankintent.agent.BankTools;

import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code query_balance} 的真实工具执行边界：复用 upstream 的工具卡（入参 schema 不变），
 * 只把执行体替换为共享库查询。这样账户查询发生在「工具确实执行」的位置，工具输出、
 * 业务结果、手机文本与可观测详情消费的是同一次查询，{@code format_balance} 不再单独读库。
 *
 * <p>upstream 快照保持只读：这里不修改 {@link BankTools}，只在 adapter 侧替换工具绑定。</p>
 *
 * <p>失败语义：数据源不可达/该客户无可用账户时，工具输出 {@code status=FAILED} 与稳定
 * {@code errorCode}，由 {@code format_balance} 原样透传到业务结果，不因工具技术执行成功
 * 就把账户查询记成业务成功。</p>
 */
final class BankWorkflowBalanceTool {

    /** 工具输出/业务结果里标注的取数来源。 */
    static final String SOURCE = "customer_account";
    /** 该工具在计划中的节点名。 */
    static final String SOURCE_TOOL = "query_balance";
    /** 工具技术执行成功但返回体不可用（状态/金额缺字段）。 */
    static final String CODE_INVALID_RESULT = "ACCOUNT_RESULT_INVALID";

    private BankWorkflowBalanceTool() { }

    /** @return 数据库驱动的 {@code query_balance} 工具；工具卡与 upstream 完全一致。 */
    static Tool dbBacked() {
        return dbBacked(null);
    }

    static Tool dbBacked(P10FixtureSeam.AccountExpectation fixture) {
        return new LocalFunction(BankTools.balance().getCard(), inputs -> execute(inputs, fixture));
    }

    /**
     * 在工具执行边界完成一次账户查询。
     *
     * @param inputs 工具入参（{@code account} 可为空/别名/账户 id/label/尾号）
     * @return 成功时 {@code status=COMPLETED} 与账户事实；失败时 {@code status=FAILED} 与错误码
     */
    static Map<String, Object> execute(Map<String, Object> inputs) {
        return execute(inputs, null);
    }

    static Map<String, Object> execute(Map<String, Object> inputs, P10FixtureSeam.AccountExpectation fixture) {
        long startedNanos = System.nanoTime();
        String outcome = "error";
        try {
            String requested = inputs.get("account") instanceof String account ? account : null;
            AccountTruthProvider.Lookup lookup = AccountTruthProvider.lookup(requested, fixture);
            if (!lookup.ok()) {
                var failure = new LinkedHashMap<String, Object>();
                failure.put("handledBy", "balance-agent");
                failure.put("status", lookup.status() == AccountTruthProvider.Status.NOT_EVALUABLE
                        ? "NOT_EVALUABLE" : "FAILED");
                // 不用 code/data/message 三键组合，避免被 ToolComponent 当成工具异常信封，
                // 从而把可读错误折叠成 WORKFLOW_TOOL_EXECUTION_FAILED。
                failure.put("errorCode", lookup.code());
                failure.put("message", lookup.message());
                failure.put("source", SOURCE);
                failure.put("sourceTool", SOURCE_TOOL);
                failure.put("queriedAccount", requested == null ? "" : requested);
                failure.put("detail", lookup.detail());
                return failure;
            }
            outcome = "success";
            AccountTruthProvider.AccountFacts facts = lookup.facts();
            var result = new LinkedHashMap<String, Object>();
            result.put("handledBy", "balance-agent");
            result.put("status", "COMPLETED");
            result.put("account", facts.label());
            result.put("accountId", facts.accountId());
            result.put("customerId", facts.customerId());
            if (facts.totalBalance() != null) {
                result.put("totalBalance", facts.totalBalance().toPlainString());
                result.put("balance", facts.availableBalance().toPlainString());
            } else {
                result.put("balance", facts.availableBalance().setScale(2, RoundingMode.HALF_UP).toPlainString());
            }
            result.put("currency", facts.currency() == null ? "CNY" : facts.currency());
            result.put("source", SOURCE);
            result.put("sourceTool", SOURCE_TOOL);
            result.put("queriedAccount", requested == null ? "" : requested);
            return result;
        } finally {
            long elapsedNanos = Math.max(0L, System.nanoTime() - startedNanos);
            WorkflowLifecycleMeters meters = WorkflowLifecycleMeters.activeOrNoop();
            meters.recordToolExecution(SOURCE_TOOL, outcome);
            meters.recordExternalDependency("sqlite", outcome, elapsedNanos);
        }
    }
}
