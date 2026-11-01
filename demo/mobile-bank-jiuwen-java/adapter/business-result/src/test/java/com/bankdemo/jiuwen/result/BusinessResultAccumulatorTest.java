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

import java.util.List;
import java.util.Map;

/**
 * D2 起点：请求级结果累积与投影快照。
 */
class BusinessResultAccumulatorTest {

    @Test void summaryUsesTheActualLatestAttemptOfEachOperationEvenWhenCallbacksAreOutOfOrder() {
        var accumulator = new BusinessResultAccumulator("DEMO");
        accumulator.accept(attempt("op-1", "call-1", 2, "COMPLETED", "COMPLETED", "TOOL_STATUS"));
        accumulator.accept(attempt("op-1", "call-1", 1, "FAILED", "BANK_UNAVAILABLE", "TOOL_CODE"));
        assertThat(accumulator.snapshot().summary()).isEqualTo("COMPLETED");
        assertThat(accumulator.snapshot().operations()).hasSize(2);
    }

    @Test void differentFinalOperationOutcomesRemainMixed() {
        var accumulator = new BusinessResultAccumulator("DEMO");
        accumulator.accept(attempt("op-1", "call-1", 1, "COMPLETED", "COMPLETED", "TOOL_STATUS"));
        accumulator.accept(attempt("op-2", "call-2", 1, "CANCELLED", "CANCELLED", "CONFIRMATION_STATUS"));
        assertThat(accumulator.snapshot().summary()).isEqualTo("MIXED");
    }

    /**
     * 真实字段顺序：operationId, toolCallId, attempt, toolName, outcome, resultCode,
     * codeSource, confirmationDecision, confirmationWaitMs, receiptKind, receipt。
     * 五个业务字段全部由调用方给出，不得在这里硬编码。
     */
    private static BusinessOperationResult attempt(String id, String toolCallId, int attempt,
            String outcome, String resultCode, String codeSource) {
        return new BusinessOperationResult(id, toolCallId, attempt, "query_balance",
                outcome, resultCode, codeSource, null, null,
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
        accumulator.accept(attempt("op-1", "call-1", 1, "FAILED", "REMOTE_UNAVAILABLE", "TOOL_STATUS"));
        accumulator.accept(attempt("op-1", "call-1", 2, "COMPLETED", "OK", "TOOL_STATUS"));

        assertThat(accumulator.size()).as("两次尝试都要留").isEqualTo(2);

        List<BusinessOperationResult> ops = accumulator.snapshot().operations();
        BusinessOperationResult failed = ops.stream().filter(o -> o.attempt() == 1).findFirst().orElseThrow();
        BusinessOperationResult completed = ops.stream().filter(o -> o.attempt() == 2).findFirst().orElseThrow();

        // 逐字段：失败那条必须真的是 FAILED + 真实失败码，不能被 helper 改写成 COMPLETED
        assertThat(failed.outcome()).isEqualTo("FAILED");
        assertThat(failed.resultCode()).isEqualTo("REMOTE_UNAVAILABLE");
        assertThat(failed.codeSource()).isEqualTo("TOOL_STATUS");
        assertThat(completed.outcome()).isEqualTo("COMPLETED");
        assertThat(completed.resultCode()).isEqualTo("OK");
        assertThat(completed.codeSource()).isEqualTo("TOOL_STATUS");
    }

    @Test
    @DisplayName("同键异内容是受控冲突，不静默丢弃")
    void sameKeyDifferentContentIsConflict() {
        BusinessResultAccumulator accumulator = new BusinessResultAccumulator("DEMO");
        accumulator.accept(attempt("op-1", "call-1", 1, "FAILED", "REMOTE_UNAVAILABLE", "TOOL_STATUS"));

        assertThatThrownBy(() -> accumulator.accept(
                attempt("op-1", "call-1", 1, "COMPLETED", "OK", "TOOL_STATUS")))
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
