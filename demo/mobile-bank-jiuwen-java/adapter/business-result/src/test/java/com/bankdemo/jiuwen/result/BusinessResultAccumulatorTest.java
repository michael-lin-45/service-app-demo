/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.bankdemo.jiuwen.result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.spec.dto.BusinessOperationResult;
import com.openjiuwen.service.spec.dto.BusinessResultProjection;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * D2 起点：请求级结果累积与投影快照。
 */
class BusinessResultAccumulatorTest {

    private static BusinessOperationResult attempt(String id, String toolCallId, int attempt,
            String outcome, String codeSource) {
        return new BusinessOperationResult(id, toolCallId, attempt, "query_balance",
                "COMPLETED", outcome, codeSource, null, null,
                "DEMO_QUERY_RESULT", Map.of("balance", 1.0, "currency", "CNY"));
    }

    private static BusinessOperationResult op(String id, String toolCallId) {
        return new BusinessOperationResult(id, toolCallId, 1, "query_balance",
                "COMPLETED", "COMPLETED", "TOOL_STATUS", null, null,
                "DEMO_QUERY_RESULT", Map.of("balance", 1.0, "currency", "CNY"));
    }

    @Test
    @DisplayName("没有操作时投影为 WAITING_SOURCE")
    void emptyAccumulatorYieldsWaitingSource() {
        BusinessResultProjection projection = new BusinessResultAccumulator("DEMO").snapshot();

        assertThat(projection.state()).isEqualTo(BusinessResultProjection.STATE_WAITING_SOURCE);
        assertThat(projection.reason()).isEqualTo(BusinessResultProjection.REASON_NO_EXTENSION);
        assertThat(projection.operations()).isEmpty();
    }

    @Test
    @DisplayName("有操作时投影为 AVAILABLE 并带 scope")
    void acceptedOperationsYieldAvailable() {
        BusinessResultAccumulator accumulator = new BusinessResultAccumulator("DEMO");
        accumulator.accept(op("op-1", "call-1"));

        BusinessResultProjection projection = accumulator.snapshot();

        assertThat(projection.state()).isEqualTo(BusinessResultProjection.STATE_AVAILABLE);
        assertThat(projection.scope()).isEqualTo("DEMO");
        assertThat(projection.operations()).hasSize(1);
    }

    @Test
    @DisplayName("完全相同的尝试被精确去重")
    void identicalAttemptIsDeduplicated() {
        BusinessResultAccumulator accumulator = new BusinessResultAccumulator("DEMO");
        accumulator.accept(op("op-1", "call-1"));
        accumulator.accept(op("op-1", "call-1"));

        assertThat(accumulator.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("同一操作的失败尝试与后续成功尝试都保留（不得 first-write-wins）")
    void retryAttemptsOfOneOperationAreRetained() {
        BusinessResultAccumulator accumulator = new BusinessResultAccumulator("DEMO");
        accumulator.accept(attempt("op-1", "call-1", 1, "FAILED", "REMOTE_UNAVAILABLE"));
        accumulator.accept(attempt("op-1", "call-1", 2, "COMPLETED", "TOOL_STATUS"));

        assertThat(accumulator.size()).as("两次尝试都要留").isEqualTo(2);
        assertThat(accumulator.snapshot().operations())
                .extracting(BusinessOperationResult::attempt)
                .containsExactlyInAnyOrder(1, 2);
    }

    @Test
    @DisplayName("同键异内容是受控冲突，不静默丢弃")
    void sameKeyDifferentContentIsConflict() {
        BusinessResultAccumulator accumulator = new BusinessResultAccumulator("DEMO");
        accumulator.accept(attempt("op-1", "call-1", 1, "FAILED", "REMOTE_UNAVAILABLE"));

        assertThatThrownBy(() -> accumulator.accept(attempt("op-1", "call-1", 1, "COMPLETED", "TOOL_STATUS")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("conflicting content");
    }

    @Test
    @DisplayName("快照是拷贝，后续累积不影响已读投影")
    void snapshotIsStable() {
        BusinessResultAccumulator accumulator = new BusinessResultAccumulator("DEMO");
        accumulator.accept(op("op-1", "call-1"));
        BusinessResultProjection first = accumulator.snapshot();

        accumulator.accept(op("op-2", "call-2"));

        assertThat(first.operations()).as("已读快照不得被后续累积改变").hasSize(1);
        assertThat(accumulator.snapshot().operations()).hasSize(2);
    }
}
