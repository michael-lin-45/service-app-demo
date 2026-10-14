/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.intent.model.IntentPromptConfig;
import com.openjiuwen.agents.intent.prompt.DefaultIntentPrompt;

import org.junit.jupiter.api.Test;

/**
 * FEAT-020 prompt 配置 fallback 补充测试（单元测试，落在 bank-demo-common）。
 *
 * <p>对应测试计划 §9.3 新增的 S-M1。钉住 {@code DefaultIntentPrompt.configuredOrDefault} 的
 * 「配置覆盖 / blank / null 回退内置默认」语义。注意框架没有 full/minimal/none 三种 mode，
 * 只有「显式配置 vs 内置默认」两态；此前的 mode 假设源于 L2 文档，与实现不符。
 */
class DefaultIntentPromptTest {
    @Test
    void fallsBackToBuiltinWhenUnconfiguredBlankOrNull() {
        // defaults()（两个空串）→ 内置默认
        assertThat(DefaultIntentPrompt.toolDescription(IntentPromptConfig.defaults()))
                .isEqualTo(DefaultIntentPrompt.TOOL_DESCRIPTION.strip());
        assertThat(DefaultIntentPrompt.routingInstructions(IntentPromptConfig.defaults()))
                .isEqualTo(DefaultIntentPrompt.ROUTING_INSTRUCTIONS.strip());

        // 显式配置 → 用配置
        IntentPromptConfig configured = new IntentPromptConfig("custom tool desc", "custom routing instr");
        assertThat(DefaultIntentPrompt.toolDescription(configured)).isEqualTo("custom tool desc");
        assertThat(DefaultIntentPrompt.routingInstructions(configured)).isEqualTo("custom routing instr");

        // blank → 内置默认
        assertThat(DefaultIntentPrompt.routingInstructions(new IntentPromptConfig(null, "   ")))
                .isEqualTo(DefaultIntentPrompt.ROUTING_INSTRUCTIONS.strip());

        // null config → 内置默认
        assertThat(DefaultIntentPrompt.toolDescription(null))
                .isEqualTo(DefaultIntentPrompt.TOOL_DESCRIPTION.strip());
        assertThat(DefaultIntentPrompt.routingInstructions(null))
                .isEqualTo(DefaultIntentPrompt.ROUTING_INSTRUCTIONS.strip());
    }
}
