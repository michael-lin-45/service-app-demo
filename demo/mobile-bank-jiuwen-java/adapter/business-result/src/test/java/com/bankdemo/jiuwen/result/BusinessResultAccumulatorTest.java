/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.bankdemo.jiuwen.result;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.dto.BusinessOperationResult;
import com.openjiuwen.service.spec.dto.BusinessResultProjection;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * D2 起点：请求级结果累积与投影快照。
 */
class BusinessResultAccumulatorTest {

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
    @DisplayName("重复 operationId 不重复计数")
    void duplicateOperationIdIsIgnored() {
        BusinessResultAccumulator accumulator = new BusinessResultAccumulator("DEMO");
        accumulator.accept(op("op-1", "call-1"));
        accumulator.accept(op("op-1", "call-1"));

        assertThat(accumulator.size()).isEqualTo(1);
        assertThat(accumulator.snapshot().operations()).hasSize(1);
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
