/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.bankdemo.jiuwen.result;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * R4/R5 返修：操作身份与等待时间。
 *
 * <p>要点：确认与执行复用同一 operation；重复回调不增尝试；真实重试才增；
 * 等待起点首次写入后不被恢复回调覆盖；缺起点或时钟倒退返回 null。</p>
 */
class BusinessOperationRegistryTest {

    private final BusinessOperationRegistry registry = new BusinessOperationRegistry();

    @Test
    @DisplayName("确认与执行复用同一 operationId")
    void confirmAndExecuteReuseOperation() {
        String first = registry.registerOrReuse("call-1", "execute_transfer");
        String second = registry.registerOrReuse("call-1", "execute_transfer");

        assertThat(second).isEqualTo(first);
        assertThat(registry.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("不同 toolCallId 得到不同 operationId")
    void differentCallsGetDifferentOperations() {
        String a = registry.registerOrReuse("call-a", "execute_transfer");
        String b = registry.registerOrReuse("call-b", "execute_transfer");

        assertThat(a).isNotEqualTo(b);
        assertThat(registry.size()).isEqualTo(2);
    }

    @Test
    @DisplayName("重复回调（同一结果对象）不增尝试")
    void repeatedCallbackDoesNotBumpAttempt() {
        registry.registerOrReuse("call-1", "query_balance");
        Object result = new Object();

        assertThat(registry.markFirstProjectionFor("call-1", result)).isTrue();
        registry.beginAttempt("call-1");
        assertThat(registry.markFirstProjectionFor("call-1", result)).isFalse();

        assertThat(registry.attemptOf("call-1")).isEqualTo(1);
    }

    @Test
    @DisplayName("真实重试（新结果对象）得到新的尝试号")
    void realRetryGetsNewAttempt() {
        registry.registerOrReuse("call-1", "query_balance");
        Object firstResult = new Object();
        Object retryResult = new Object();

        registry.markFirstProjectionFor("call-1", firstResult);
        registry.beginAttempt("call-1");
        registry.markFirstProjectionFor("call-1", retryResult);
        registry.beginAttempt("call-1");

        assertThat(registry.attemptOf("call-1")).isEqualTo(2);
        assertThat(registry.operationIdOf("call-1"))
                .as("重试仍属同一业务操作")
                .isNotBlank();
    }

    @Test
    @DisplayName("等待起点首次写入，恢复回调不覆盖")
    void waitStartIsNotOverwrittenOnResume() {
        registry.registerOrReuse("call-1", "execute_transfer");
        registry.markWaitStart("call-1", 0L);
        // 恢复时的回调又写一次：必须无效，否则等待会被算成近 0
        registry.markWaitStart("call-1", 900_000_000L);

        assertThat(registry.waitMillis("call-1", 1_500_000_000L))
                .as("应从首次起点计算真实等待")
                .isEqualTo(1500L);
    }

    @Test
    @DisplayName("缺起点或时钟倒退返回 null，不造 0")
    void missingOrBackwardsStartYieldsNull() {
        registry.registerOrReuse("call-1", "execute_transfer");
        assertThat(registry.waitMillis("call-1", 1_000L)).isNull();

        registry.markWaitStart("call-1", 5_000_000L);
        assertThat(registry.waitMillis("call-1", 1_000L))
                .as("时钟倒退不得返回 0")
                .isNull();
    }

    @Test
    @DisplayName("给出决定后清除起点，下一操作重新计时")
    void clearWaitStartResetsForNextOperation() {
        registry.registerOrReuse("call-1", "execute_transfer");
        registry.markWaitStart("call-1", 0L);
        registry.clearWaitStart("call-1");

        assertThat(registry.waitMillis("call-1", 1_000_000_000L)).isNull();
    }
}
