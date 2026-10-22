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

import java.util.LinkedHashMap;
import java.util.Map;

/** Snapshot/restore of the request-scoped capture through the trusted factory. */
class BusinessResultCaptureSnapshotTest {

    @Test
    @DisplayName("快照恢复保留操作/尝试/确认/冻结条目与投影")
    void snapshotRestoresOperationsAttemptsConfirmationAndFrozenEntries() {
        BankBusinessResultCaptureFactory factory = new BankBusinessResultCaptureFactory("DEMO");
        BankBusinessResultCapture capture = (BankBusinessResultCapture) factory.create("c-1");
        String operationId = capture.registry().registerAtStart("call-1", "query_balance");
        int attempt = capture.registry().beginAttempt("call-1");
        capture.registry().recordConfirmation("call-1", "CONFIRMED", 1200L);
        assertThat(capture.registry().claimExecution("inv-1", 0)).isTrue();
        BusinessOperationResult result = new BusinessOperationResult(operationId, "call-1", attempt,
                "query_balance", "COMPLETED", null, "TOOL_STATUS", "CONFIRMED", 1200L, "DEMO_QUERY_RESULT",
                Map.of("balance", 100));
        capture.registry().freeze("inv-1", 0, result);
        capture.accumulator().accept(result);

        Map<String, Object> snapshot = capture.snapshot();
        assertThat(snapshot.toString()).doesNotContain("waitStart", "nanoTime", "nano");
        BankBusinessResultCapture restored = factory.restore(snapshot);

        assertThat(restored.registry().operationIdOf("call-1")).isEqualTo(operationId);
        assertThat(restored.registry().attemptOf("call-1")).isEqualTo(2);
        assertThat(restored.registry().confirmationDecisionOf("call-1")).isEqualTo("CONFIRMED");
        assertThat(restored.registry().confirmationWaitOf("call-1")).isEqualTo(1200L);
        assertThat(restored.registry().frozenOf("inv-1", 0)).isEqualTo(result);
        assertThat(restored.registry().claimExecution("inv-1", 0))
                .as("already claimed execution stays idempotent after restore")
                .isFalse();
        BusinessResultProjection projection = restored.projection();
        assertThat(projection.operations()).hasSize(1);
        assertThat(projection.operations().get(0)).isEqualTo(result);
        assertThat(restored.profile()).isSameAs(factory.profile());
    }

    @Test
    @DisplayName("恢复拒绝 scope 不符或结构未知的快照")
    void restoreRejectsForeignScopeAndUnknownShape() {
        BankBusinessResultCaptureFactory factory = new BankBusinessResultCaptureFactory("DEMO");
        BankBusinessResultCapture capture = (BankBusinessResultCapture) factory.create("c-2");
        Map<String, Object> snapshot = capture.snapshot();
        Map<String, Object> foreign = new LinkedHashMap<>(snapshot);
        foreign.put("scope", "LIVE");
        assertThatThrownBy(() -> factory.restore(foreign)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> factory.restore(Map.of("scope", "DEMO"))).isInstanceOf(IllegalArgumentException.class);
    }
}
