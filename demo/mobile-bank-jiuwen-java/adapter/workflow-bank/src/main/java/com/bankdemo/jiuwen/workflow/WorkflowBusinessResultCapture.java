/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.BankBusinessResultCapture;
import com.bankdemo.jiuwen.result.BankBusinessResultCaptureFactory;
import com.bankdemo.jiuwen.result.BankBusinessResultProjector;
import com.openjiuwen.service.spec.dto.BusinessOperationResult;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Request-scoped transfer projection adapter. It sees only the actual transfer tool
 * return after the workflow's existing failure predicate has accepted the node.
 */
final class WorkflowBusinessResultCapture {
    private final String inputTurnId;
    private final BankBusinessResultCapture capture;
    private final BankBusinessResultProjector projector = new BankBusinessResultProjector();

    private WorkflowBusinessResultCapture(String inputTurnId, BankBusinessResultCapture capture) {
        if (inputTurnId == null || inputTurnId.isBlank()) {
            throw new IllegalArgumentException("INPUT_TURN_ID_REQUIRED");
        }
        this.inputTurnId = inputTurnId;
        this.capture = Objects.requireNonNull(capture, "capture");
    }

    static WorkflowBusinessResultCapture create(String inputTurnId) {
        var created = new BankBusinessResultCaptureFactory("DEMO").create(inputTurnId);
        if (!(created instanceof BankBusinessResultCapture bankCapture)) {
            throw new IllegalStateException("BANK_CAPTURE_FACTORY_TYPE_MISMATCH");
        }
        return new WorkflowBusinessResultCapture(inputTurnId, bankCapture);
    }

    Optional<BusinessOperationResult> recordToolResult(String nodeId, String toolName, String executionId,
            Object actualWorkflowOutput, Instant resultReturnedAtUtc) {
        if (!"execute_transfer".equals(nodeId) || !BankWorkflowPlans.TRANSFER_TOOL.equals(toolName)) {
            return Optional.empty();
        }
        if (executionId == null || executionId.isBlank() || resultReturnedAtUtc == null) {
            return Optional.empty();
        }

        String toolCallId = "workflow:" + inputTurnId + ":" + nodeId;
        var registry = capture.registry();
        registry.registerAtStart(toolCallId, toolName);
        if (!registry.claimExecution(executionId, 1)) {
            return Optional.empty();
        }
        int attempt = registry.beginAttempt(toolCallId);
        String operationId = registry.operationIdOf(toolCallId);
        Optional<BusinessOperationResult> projected = projector.fromExecutedTool(operationId, toolCallId,
                attempt, toolName, strictTransferBody(actualWorkflowOutput));
        if (projected.isEmpty()) {
            return Optional.empty();
        }
        BusinessOperationResult value = projected.get();
        BusinessOperationResult timed = new BusinessOperationResult(value.operationId(), value.toolCallId(),
                value.attempt(), value.toolName(), value.outcome(), value.resultCode(), value.codeSource(),
                value.confirmationDecision(), value.confirmationWaitMs(), value.receiptKind(), value.receipt(),
                resultReturnedAtUtc);
        BusinessOperationResult frozen = registry.freeze(executionId, 1, timed);
        capture.accumulator().accept(frozen);
        return Optional.of(frozen);
    }

    com.openjiuwen.service.spec.dto.BusinessResultProjection projection() {
        return capture.projection();
    }

    com.openjiuwen.service.spec.spi.BusinessResultCapture sdkCapture() {
        return capture;
    }

    private static Object strictTransferBody(Object raw) {
        if (!(raw instanceof Map<?, ?> envelope) || !envelope.containsKey("errCode")) {
            return raw;
        }
        if (!(envelope.get("errCode") instanceof Integer code) || code != 0
                || !(envelope.get("data") instanceof Map<?, ?>)) {
            return null;
        }
        return envelope.get("data");
    }
}
