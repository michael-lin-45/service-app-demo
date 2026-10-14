/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.intent.api.IntentExecutionContext;
import com.openjiuwen.agents.intent.model.InitializedIntents;
import com.openjiuwen.agents.intent.model.IntentCatalogSnapshot;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * FEAT-020 {@code IntentExecutionContext} 快照边界补充测试（单元测试，落在 bank-demo-common）。
 *
 * <p>对应测试计划 §9.3 新增的 S-R1。钉住「无 user message 时 latestUserInput 为空、conversation 为空」
 * 的分支。通过反射调用 package-private 的 {@code create} 构造 context（不注入 ModelContext）。
 */
class IntentExecutionContextSnapshotTest {
    @Test
    void latestUserInputEmptyWithoutUserMessage() throws Exception {
        IntentExecutionContext context = create(IntentSuiteConfig.defaults(),
                new IntentCatalogSnapshot(0L, new InitializedIntents(List.of(), null)));

        assertThat(context.latestUserInput())
                .as("无 user message 时 latestUserInput 应为 empty")
                .isEmpty();
        assertThat(context.conversation())
                .as("无 ModelContext 时 conversation 应为空列表")
                .isEmpty();
    }

    private static IntentExecutionContext create(IntentSuiteConfig config, IntentCatalogSnapshot snapshot)
            throws Exception {
        var method = IntentExecutionContext.class.getDeclaredMethod("create", IntentSuiteConfig.class,
                IntentCatalogSnapshot.class, Map.class, Map.class);
        method.setAccessible(true);
        Object result = method.invoke(null, config, snapshot, Map.of("semantic", "query"), Map.of());
        if (result instanceof IntentExecutionContext context) {
            return context;
        }
        throw new AssertionError(
                "create returned an unexpected type: " + (result == null ? "null" : result.getClass()));
    }
}
