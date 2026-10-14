/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.agent;

import com.openjiuwen.agents.intent.spi.IntentResultFunction;
import com.openjiuwen.agents.intent.model.FinishAction;
import com.openjiuwen.agents.intent.model.InvokeToolAction;
import com.openjiuwen.agents.intent.result.A2ADelegateIntentResultFunction;

import java.util.Map;

/**
 * Result functions referenced by the Intent Agent YAML configuration.
 *
 * @since 0.1.0
 */
public final class BankIntentFunctions {
    private static final String FALLBACK_REPLY = "未匹配到可执行的银行业务或本地能力，请补充说明。";

    private BankIntentFunctions() {
    }

    /**
     * Creates a result function that invokes a Tool with the matched semantic as its query.
     *
     * @param toolName
     *            target Tool name
     *
     * @return intent result function
     */
    public static IntentResultFunction invokeWithQuery(String toolName) {
        return context -> new InvokeToolAction(toolName, Map.of("query", context.routingSemantic()));
    }

    /**
     * Creates the current-date Tool result function.
     *
     * @return intent result function
     */
    public static IntentResultFunction currentDate() {
        return context -> new InvokeToolAction(BankTools.CURRENT_DATE, Map.of());
    }

    /**
     * Creates the demo fallback result function.
     *
     * <p>
     * 兜底话术就是要回给用户的最终答复，所以返回 {@link FinishAction} 直接结束本轮，避免模型改写或忽略这句拒绝。
     *
     * @return intent result function
     */
    public static IntentResultFunction fallback() {
        return context -> new FinishAction(
                Map.of("handledBy", "intent-agent", "status", "UNMATCHED", "message", FALLBACK_REPLY), FALLBACK_REPLY);
    }

    /**
     * Creates a remote fallback result function that delegates to a remote Agent.
     *
     * <p>FEAT-020 §2.8：fallback 可绑定远端 Agent。与本地 {@link #fallback()} 返回
     * {@link FinishAction} 不同，本函数返回 {@code a2a_delegate} 调用动作，把用户请求语义委托给
     * 指定 {@code remoteAgentId} 对应的远端 Agent（目标必须在 intent-agent-runtime 的
     * {@code remote-agents} 中注册，才能被 Runtime 解析出 url）。
     *
     * @param remoteAgentId remote-agents 里注册的稳定目标标识（如 {@code general-assistant-agent}）
     * @return intent result function
     */
    public static IntentResultFunction remoteFallback(String remoteAgentId) {
        return context -> new InvokeToolAction(A2ADelegateIntentResultFunction.TOOL_NAME,
                Map.of("agentName", remoteAgentId, "remoteInput", context.routingSemantic()));
    }
}
