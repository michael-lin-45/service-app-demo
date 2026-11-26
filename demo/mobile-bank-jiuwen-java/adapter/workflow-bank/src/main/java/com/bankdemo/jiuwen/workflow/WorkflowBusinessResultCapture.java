/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.BankBusinessResultCapture;
import com.bankdemo.jiuwen.result.BankBusinessResultCaptureFactory;
import com.bankdemo.jiuwen.result.BankBusinessResultProjector;
import com.mobilebank.contract.KnowledgeEvidence;
import com.openjiuwen.service.spec.dto.BusinessOperationResult;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Request-scoped bank result adapter. It sees actual tool returns after the workflow's
 * existing failure predicate has accepted the node.
 */
final class WorkflowBusinessResultCapture {
    private final String inputTurnId;
    private final BankBusinessResultCapture capture;
    private final boolean recommendationEnabled;
    private final BankBusinessResultProjector projector;

    private WorkflowBusinessResultCapture(String inputTurnId, BankBusinessResultCapture capture,
            boolean recommendationEnabled) {
        if (inputTurnId == null || inputTurnId.isBlank()) {
            throw new IllegalArgumentException("INPUT_TURN_ID_REQUIRED");
        }
        this.inputTurnId = inputTurnId;
        this.capture = Objects.requireNonNull(capture, "capture");
        this.recommendationEnabled = recommendationEnabled;
        this.projector = new BankBusinessResultProjector(recommendationEnabled);
    }

    static WorkflowBusinessResultCapture create(String inputTurnId) {
        return create(inputTurnId, false);
    }

    static WorkflowBusinessResultCapture create(String inputTurnId, boolean recommendationEnabled) {
        var created = new BankBusinessResultCaptureFactory("DEMO", null, recommendationEnabled).create(inputTurnId);
        if (!(created instanceof BankBusinessResultCapture bankCapture)) {
            throw new IllegalStateException("BANK_CAPTURE_FACTORY_TYPE_MISMATCH");
        }
        return new WorkflowBusinessResultCapture(inputTurnId, bankCapture, recommendationEnabled);
    }

    Optional<BusinessOperationResult> recordToolResult(String nodeId, String toolName, String executionId,
            Object actualWorkflowOutput, Instant resultReturnedAtUtc) {
        if (!isObservedBankTool(nodeId, toolName)) {
            return Optional.empty();
        }
        if (executionId == null || executionId.isBlank() || resultReturnedAtUtc == null) {
            return Optional.empty();
        }

        return recordVerifiedResult(nodeId, toolName, executionId, strictToolBody(actualWorkflowOutput), resultReturnedAtUtc);
    }

    Optional<BusinessOperationResult> recordProductExplanation(String nodeId, String executionId,
            Object actualRouterOutput, Instant resultReturnedAtUtc) {
        if (!"select_product".equals(nodeId) || executionId == null || executionId.isBlank()
                || resultReturnedAtUtc == null || !(actualRouterOutput instanceof Map<?, ?> router)
                || !"READY".equals(router.get("classification"))
                || !(router.get("sharedResult") instanceof Map<?, ?> sharedResult)) {
            return Optional.empty();
        }
        Object rawBody = strictToolBody(sharedResult);
        if (!(rawBody instanceof Map<?, ?> body) || !"COMPLETED".equals(body.get("status"))
                || !"shared_product_knowledge".equals(body.get("sourceTool"))
                || !(body.get("product") instanceof String productName)
                || !(body.get("ragEvidence") instanceof Map<?, ?> rawEvidence)) {
            return Optional.empty();
        }
        var product = BankProductCatalog.find(productName).orElse(null);
        if (product == null || !product.name().equals(productName)) {
            return Optional.empty();
        }
        Map<String, Object> evidence = KnowledgeEvidence.project(rawEvidence, product.code());
        if (evidence == null || !"HIT".equals(evidence.get("retrievalOutcome"))
                || !"HIT".equals(evidence.get("businessOutcome"))
                || !"RAG_KNOWLEDGE_BASE".equals(evidence.get("evidenceSource"))
                || !(evidence.get("references") instanceof List<?> references) || references.size() != 1
                || !(references.get(0) instanceof Map<?, ?> reference)
                || !product.code().equals(reference.get("productCode"))
                || !safeProductIdentifier(reference.get("documentId"))
                || !safeProductIdentifier(reference.get("sourceVersion"))) {
            return Optional.empty();
        }
        Map<String, Object> normalized = Map.of(
                "status", "COMPLETED",
                "sourceTool", "shared_product_knowledge",
                "retrievalOutcome", "HIT",
                "businessOutcome", "HIT",
                "evidenceSource", "RAG_KNOWLEDGE_BASE",
                "product_code", product.code(),
                "document_id", reference.get("documentId"),
                "source_version", reference.get("sourceVersion"));
        return recordVerifiedResult("select_product", "shared_product_knowledge", executionId,
                normalized, resultReturnedAtUtc);
    }

    private Optional<BusinessOperationResult> recordVerifiedResult(String nodeId, String toolName, String executionId,
            Object actualResult, Instant resultReturnedAtUtc) {
        String toolCallId = "workflow:" + inputTurnId + ":" + nodeId;
        var registry = capture.registry();
        registry.registerAtStart(toolCallId, toolName);
        if (!registry.claimExecution(executionId, 1)) {
            return Optional.empty();
        }
        int attempt = registry.beginAttempt(toolCallId);
        String operationId = registry.operationIdOf(toolCallId);
        Optional<BusinessOperationResult> projected = projector.fromExecutedTool(operationId, toolCallId,
                attempt, toolName, actualResult);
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

    private static boolean safeProductIdentifier(Object value) {
        return value instanceof String text && !text.isBlank() && text.length() <= 128
                && text.codePoints().noneMatch(Character::isISOControl);
    }

    private boolean isObservedBankTool(String nodeId, String toolName) {
        if ("query_balance".equals(nodeId) && BankWorkflowPlans.BALANCE_TOOL.equals(toolName)) return true;
        if ("execute_transfer".equals(nodeId) && BankWorkflowPlans.TRANSFER_TOOL.equals(toolName)) return true;
        return recommendationEnabled && "recommend_wealth_tool".equals(nodeId)
                && BankWorkflowPlans.WEALTH_TOOL.equals(toolName);
    }

    com.openjiuwen.service.spec.dto.BusinessResultProjection projection() {
        return capture.projection();
    }

    com.openjiuwen.service.spec.spi.BusinessResultCapture sdkCapture() {
        return capture;
    }

    private static Object strictToolBody(Object raw) {
        Object current = raw;
        // OpenJiuwen's ToolComponent wraps its result once; HTTP tools may already return
        // their own errCode/data envelope inside that wrapper.
        for (int depth = 0; depth < 2; depth++) {
            if (!(current instanceof Map<?, ?> envelope) || !envelope.containsKey("errCode")) {
                return current;
            }
            if (!(envelope.get("errCode") instanceof Integer code) || code != 0
                    || !(envelope.get("data") instanceof Map<?, ?> data)) {
                return null;
            }
            current = data;
        }
        return current;
    }
}
