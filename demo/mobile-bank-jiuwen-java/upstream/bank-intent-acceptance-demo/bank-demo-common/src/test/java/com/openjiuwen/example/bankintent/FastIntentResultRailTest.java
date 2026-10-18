/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.intent.fast.FastIntentCheckpoint;
import com.openjiuwen.agents.intent.fast.FastIntentInvocationKind;
import com.openjiuwen.agents.intent.fast.FastIntentInvocationState;
import com.openjiuwen.agents.intent.fast.FastIntentResultRail;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * #308/#309 跨包契约测试：经 public FastIntentResultRail.afterToolCall 入口，
 * 断言「是否触发 forceFinish」这一可观察副作用（FastIntentResultClassifier 为 package-private，
 * example 包无法直接调用 classify）。红测试断言 <em>预期</em> 行为，失败即生产缺陷。
 *
 * @since 0.1.2
 */
class FastIntentResultRailTest {
    private static final String PREFIX = "fast-intent:";

    // 上游 pending() 里 register(id, intentId) 是 package-private，跨包不可调；
    // 用 checkpoint 构造恢复 toolCallId="fast-intent:one"，等价建立 tool 所有权。
    private static FastIntentInvocationState pending() {
        return new FastIntentInvocationState(FastIntentInvocationKind.REMOTE_RESULT_RESUME, "余额",
                new FastIntentCheckpoint("fast-intent:one", 0, Set.of(), Set.of()));
    }

    private static AgentCallbackContext context(FastIntentInvocationState state, ToolCallInputs inputs) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("run_context", Map.of(FastIntentInvocationState.KEY, state));
        return AgentCallbackContext.builder().inputs(inputs).extra(extra).build();
    }

    private static ToolCallInputs result(Object value) {
        return ToolCallInputs.builder().toolName("a2a_delegate")
                .toolCall(ToolCall.builder().id("fast-intent:one").name("a2a_delegate").arguments("{}").build())
                .toolResult(value).build();
    }

    @Test
    void nullInterruptFieldShouldTriggerCompletionForceFinish() {
        // #308：{"_interrupt": null} 表示无中断，应判 COMPLETE 并触发 forceFinish；
        // 当前 classifier 用 containsKey("_interrupt")，null 值也命中 → 误判 INCOMPLETE → 无 forceFinish。
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("ok", true);
        value.put("_interrupt", null);
        AgentCallbackContext ctx = context(pending(), result(value));
        new FastIntentResultRail(PREFIX).afterToolCall(ctx);
        assertThat(ctx.hasForceFinishRequest()).as("_interrupt=null 应判 COMPLETE 并触发 forceFinish").isTrue();
    }

    @Test
    void stringFalseOkShouldNotTriggerForceFinish() {
        // #309：{"ok": "false"}（字符串失败标记）应判 FAILURE，不触发 forceFinish；
        // 当前 classifier 用 Boolean.FALSE.equals(...)，字符串 "false" 不匹配 → 误判 COMPLETE → 触发 forceFinish。
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("ok", "false");
        AgentCallbackContext ctx = context(pending(), result(value));
        new FastIntentResultRail(PREFIX).afterToolCall(ctx);
        assertThat(ctx.hasForceFinishRequest()).as("ok=\"false\"（字符串）应判 FAILURE，不触发 forceFinish").isFalse();
    }
}