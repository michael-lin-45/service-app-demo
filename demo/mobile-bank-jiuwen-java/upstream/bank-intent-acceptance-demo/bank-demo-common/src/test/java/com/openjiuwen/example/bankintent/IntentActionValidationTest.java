/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.intent.api.IntentSuite;
import com.openjiuwen.agents.intent.initializer.DefaultIntentInitializer;
import com.openjiuwen.agents.intent.model.CustomIntentRegistration;
import com.openjiuwen.agents.intent.model.FinishAction;
import com.openjiuwen.agents.intent.model.IntentCatalogInput;
import com.openjiuwen.agents.intent.model.IntentDecisionStatus;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.agents.intent.model.InvokeToolAction;
import com.openjiuwen.agents.intent.model.ReturnAction;
import com.openjiuwen.agents.intent.spi.IntentResultFunction;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * FEAT-020 {@code IntentSuite.isValidAction} 细分负向补充测试（单元测试，落在 bank-demo-common）。
 *
 * <p>对应测试计划 §9.3 新增的 S-N1~S-N5。钉住 isValidAction 对非法 action 的拦截分支。
 * 说明：{@code IntentAction} 是 sealed interface（仅三种实现），「自定义实现 → return false」不可达；
 * {@code InvokeToolAction} 构造器已把 {@code arguments=null} 转成 {@code Map.of()}，故 arguments null
 * 分支是冗余防御——两者均不落地测试，仅记录。
 */
class IntentActionValidationTest {
    // ---------------------------------------------------------------------------------------------
    // S-N1：ReturnAction.result 为 Throwable → FAILED
    // ---------------------------------------------------------------------------------------------
    @Test
    void returnActionWithThrowableResultShouldFail() {
        IntentSuite suite = suiteReturning(context -> new ReturnAction(new IllegalStateException("defect")));

        assertThat(suite.resolve(Map.of("semantic", "x"), Map.of()).status())
                .as("ReturnAction.result 为 Throwable 应判为非法 action 转 FAILED")
                .isEqualTo(IntentDecisionStatus.FAILED);
    }

    // ---------------------------------------------------------------------------------------------
    // S-N2：FinishAction.result 为 Throwable → FAILED
    // ---------------------------------------------------------------------------------------------
    @Test
    void finishActionWithThrowableResultShouldFail() {
        IntentSuite suite = suiteReturning(
                context -> new FinishAction(new IllegalStateException("defect"), "answer"));

        assertThat(suite.resolve(Map.of("semantic", "x"), Map.of()).status())
                .as("FinishAction.result 为 Throwable 应判为非法 action 转 FAILED")
                .isEqualTo(IntentDecisionStatus.FAILED);
    }

    // ---------------------------------------------------------------------------------------------
    // S-N3：FinishAction.output 为 null → FAILED（与 blank 区分）
    // ---------------------------------------------------------------------------------------------
    @Test
    void finishActionWithNullOutputShouldFail() {
        IntentSuite suite = suiteReturning(context -> new FinishAction("evidence", null));

        assertThat(suite.resolve(Map.of("semantic", "x"), Map.of()).status())
                .as("FinishAction.output 为 null 应判为非法 action 转 FAILED")
                .isEqualTo(IntentDecisionStatus.FAILED);
    }

    // ---------------------------------------------------------------------------------------------
    // S-N4：InvokeToolAction.toolName 为 null → FAILED
    // ---------------------------------------------------------------------------------------------
    @Test
    void invokeToolActionWithNullToolNameShouldFail() {
        IntentSuite suite = suiteReturning(context -> new InvokeToolAction(null, Map.of("a", "b")));

        assertThat(suite.resolve(Map.of("semantic", "x"), Map.of()).status())
                .as("InvokeToolAction.toolName 为 null 应判为非法 action 转 FAILED")
                .isEqualTo(IntentDecisionStatus.FAILED);
    }

    // ---------------------------------------------------------------------------------------------
    // S-N5：InvokeToolAction.toolName 为 blank → FAILED
    // ---------------------------------------------------------------------------------------------
    @Test
    void invokeToolActionWithBlankToolNameShouldFail() {
        IntentSuite suite = suiteReturning(context -> new InvokeToolAction("  ", Map.of("a", "b")));

        assertThat(suite.resolve(Map.of("semantic", "x"), Map.of()).status())
                .as("InvokeToolAction.toolName 为 blank 应判为非法 action 转 FAILED")
                .isEqualTo(IntentDecisionStatus.FAILED);
    }

    // ---------------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------------
    private static IntentSuite suiteReturning(IntentResultFunction resultFunction) {
        IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.defaults())
                .initializer(new DefaultIntentInitializer())
                .matcher(context -> List
                        .of(context.catalogSnapshot().initializedIntents().matchableIntents().get(0)))
                .build();
        suite.replaceCatalog(new IntentCatalogInput(List.of(),
                List.of(new CustomIntentRegistration("intent", "intent description", resultFunction)), null));
        return suite;
    }
}
