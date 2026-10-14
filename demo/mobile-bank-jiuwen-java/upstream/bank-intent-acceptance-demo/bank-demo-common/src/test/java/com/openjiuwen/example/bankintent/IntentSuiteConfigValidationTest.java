/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;

import com.openjiuwen.agents.intent.model.IntentSuiteConfig;

import org.junit.jupiter.api.Test;

/**
 * FEAT-020 {@code IntentSuiteConfig} 有限性与非空校验补充测试（单元测试，落在 bank-demo-common）。
 *
 * <p>对应测试计划 §9.3 新增的 S-Q1。钉住 compact constructor 的防御：matchThreshold 非有限
 * （NaN/Infinity）抛 {@code IllegalArgumentException}，prompt/extensionOptions 为 null 抛 NPE。
 * 与 S-D1（越界值静默通过，缺陷）形成对照——「有限但越界」不校验，「非有限」校验存在。
 */
class IntentSuiteConfigValidationTest {
    @Test
    void rejectsNonFiniteThresholdAndNullPromptOrOptions() {
        assertAll(
                () -> assertThatThrownBy(() -> IntentSuiteConfig.builder().matchThreshold(Double.NaN).build())
                        .as("matchThreshold=NaN 应抛 IllegalArgumentException")
                        .isInstanceOf(IllegalArgumentException.class),
                () -> assertThatThrownBy(
                        () -> IntentSuiteConfig.builder().matchThreshold(Double.POSITIVE_INFINITY).build())
                                .as("matchThreshold=+Infinity 应抛 IllegalArgumentException")
                                .isInstanceOf(IllegalArgumentException.class),
                () -> assertThatThrownBy(() -> IntentSuiteConfig.builder().prompt(null).build())
                        .as("prompt=null 应抛 NullPointerException")
                        .isInstanceOf(NullPointerException.class),
                () -> assertThatThrownBy(() -> IntentSuiteConfig.builder().extensionOptions(null).build())
                        .as("extensionOptions=null 应抛 NullPointerException")
                        .isInstanceOf(NullPointerException.class));
    }
}
