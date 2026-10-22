/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.bankdemo.jiuwen.result;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.dto.BusinessOperationResult;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * R4/R5 返修：执行身份与幂等。
 *
 * <p>执行身份用 kernel 分配的 executionOrdinal；重复回调由 claimExecution 原子拒绝；
 * 空白 toolCallId 不建哨兵；等待起点只在真实中断时写入且不覆盖。</p>
 */
class BusinessOperationRegistryTest {

    private final BusinessOperationRegistry registry = new BusinessOperationRegistry();

    private static BusinessOperationResult result(String operationId) {
        return new BusinessOperationResult(operationId, "call-1", 1, "query_balance",
                "COMPLETED", "COMPLETED", "TOOL_STATUS", null, null, "DEMO_QUERY_RESULT",
                Map.of("balance", 1, "currency", "CNY"));
    }

    @Test
    @DisplayName("确认与执行复用同一 operationId")
    void registerIsIdempotent() {
        String first = registry.registerAtStart("call-1", "execute_transfer");
        String second = registry.registerAtStart("call-1", "execute_transfer");

        assertThat(second).isEqualTo(first);
        assertThat(registry.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("空白 toolCallId 不建哨兵，返回 null")
    void blankToolCallIdIsRejected() {
        assertThat(registry.registerAtStart(null, "query_balance")).isNull();
        assertThat(registry.registerAtStart("  ", "query_balance")).isNull();
        assertThat(registry.size()).as("不得共用 <unknown> 桶").isZero();
    }

    @Test
    @DisplayName("同一 executionOrdinal 只能认领一次")
    void claimIsAtomicAndOneShot() {
        assertThat(registry.claimExecution(7)).isTrue();
        assertThat(registry.claimExecution(7)).as("重复回调必须被拒绝").isFalse();
        assertThat(registry.claimExecution(8)).isTrue();
    }

    @Test
    @DisplayName("不同 invocation 的同号执行互不冲突")
    void sameOrdinalInDifferentInvocationsIsIndependent() {
        assertThat(registry.claimExecution("inv-1", 0)).isTrue();
        assertThat(registry.claimExecution("inv-1", 0)).as("同 invocation 重复回调仍拒绝").isFalse();
        assertThat(registry.claimExecution("inv-2", 0))
                .as("第二个 invocation 的 0 号是新执行，不能被第一个 invocation 拦掉")
                .isTrue();
    }

    @Test
    @DisplayName("冻结按 invocation+ordinal 隔离")
    void freezeIsScopedByInvocation() {
        BusinessOperationResult first = result("op-inv1");
        BusinessOperationResult second = result("op-inv2");
        registry.freeze("inv-1", 0, first);

        assertThat(registry.frozenOf("inv-1", 0)).isSameAs(first);
        assertThat(registry.frozenOf("inv-2", 0)).as("别的 invocation 同号未冻结").isNull();
        registry.freeze("inv-2", 0, second);
        assertThat(registry.frozenOf("inv-2", 0)).isSameAs(second);
    }

    @Test
    @DisplayName("每次真实执行递增尝试号")
    void attemptsCountRealExecutions() {
        registry.registerAtStart("call-1", "query_balance");
        assertThat(registry.beginAttempt("call-1")).isEqualTo(1);
        assertThat(registry.beginAttempt("call-1")).isEqualTo(2);
    }

    @Test
    @DisplayName("冻结结果首次写入后不被覆盖")
    void freezeKeepsFirstValue() {
        registry.registerAtStart("call-1", "query_balance");
        BusinessOperationResult first = result("op-1");
        BusinessOperationResult second = result("op-2");

        assertThat(registry.freeze(3, first)).isSameAs(first);
        assertThat(registry.freeze(3, second)).as("同一执行只能冻一条").isSameAs(first);
        assertThat(registry.frozenOf(3)).isSameAs(first);
    }

    @Test
    @DisplayName("等待起点首次写入不被恢复回调覆盖")
    void waitStartIsNotOverwritten() {
        registry.registerAtStart("call-1", "execute_transfer");
        registry.markWaitStart("call-1", 0L);
        registry.markWaitStart("call-1", 900_000_000L);

        assertThat(registry.waitMillis("call-1", 1_500_000_000L)).isEqualTo(1500L);
    }

    @Test
    @DisplayName("缺起点或时钟倒退返回 null，不造 0")
    void missingOrBackwardsStartYieldsNull() {
        registry.registerAtStart("call-1", "execute_transfer");
        assertThat(registry.waitMillis("call-1", 1_000L)).isNull();

        registry.markWaitStart("call-1", 5_000_000L);
        assertThat(registry.waitMillis("call-1", 1_000L)).isNull();
    }

    @Test
    @DisplayName("未登记的工具调用不产生等待起点")
    void unregisteredCallHasNoWaitStart() {
        registry.markWaitStart("call-missing", 0L);
        assertThat(registry.waitMillis("call-missing", 1_000_000L)).isNull();
    }
}
