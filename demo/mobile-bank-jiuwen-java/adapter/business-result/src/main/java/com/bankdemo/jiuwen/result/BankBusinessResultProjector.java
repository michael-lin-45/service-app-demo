/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.bankdemo.jiuwen.result;

import com.openjiuwen.service.spec.dto.BusinessOperationResult;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Projects a <b>real tool execution result</b> into an immutable business
 * operation record.
 *
 * <p>Trust boundary: this class must only be called from the actual tool
 * execution exit. It never inspects model output, metadata, spans or logs, and
 * a same-named value from those sources is not accepted as a result.</p>
 *
 * <p>Rules (79 §3.2 / 实施计划 Task 2):</p>
 * <ul>
 *   <li>unregistered tool ⇒ no projection;</li>
 *   <li>non-{@code Map} result ⇒ no projection;</li>
 *   <li>{@code ok=false} conflict ⇒ no projection (a failure must not look successful);</li>
 *   <li>{@code status} must be exactly {@code COMPLETED};</li>
 *   <li>every required return field must be present and non-null — a legal
 *       {@code 0} value is accepted;</li>
 *   <li>{@code resultCode} came from the tool's own {@code status}, so
 *       {@code codeSource = TOOL_STATUS}; the scenario is DEMO.</li>
 * </ul>
 *
 * @since 0.1.17
 */
public final class BankBusinessResultProjector {

    /**
     * Project one real tool execution.
     *
     * @param operationId     server-generated operation id
     * @param toolCallId      actual tool-call id
     * @param attempt         attempt number from the execution record
     * @param toolName        actual tool name
     * @param actualToolResult the object the tool actually returned
     * @return projection when the result is trustworthy and complete
     */
    public Optional<BusinessOperationResult> fromExecutedTool(
            String operationId,
            String toolCallId,
            int attempt,
            String toolName,
            Object actualToolResult) {

        Optional<BankBusinessResultBindings.OperationBinding> binding =
                BankBusinessResultBindings.find(toolName);
        if (binding.isEmpty()) {
            return Optional.empty();
        }
        if (!(actualToolResult instanceof Map<?, ?> result)) {
            return Optional.empty();
        }

        // A failure result must never be projected as success.
        if (Boolean.FALSE.equals(result.get("ok"))) {
            return Optional.empty();
        }

        Object status = result.get("status");
        if (!BankBusinessResultBindings.STATUS_COMPLETED.equals(status)) {
            return Optional.empty();
        }

        for (String field : binding.get().requiredFields()) {
            Object value = result.get(field);
            if (value == null) {
                return Optional.empty();
            }
        }

        Map<String, Object> receipt = new LinkedHashMap<>();
        result.forEach((key, value) -> receipt.put(String.valueOf(key), value));

        return Optional.of(new BusinessOperationResult(
                operationId,
                toolCallId,
                attempt,
                toolName,
                BankBusinessResultBindings.STATUS_COMPLETED,
                String.valueOf(status),
                BankBusinessResultBindings.CODE_SOURCE_TOOL_STATUS,
                null,
                null,
                binding.get().receiptKind(),
                receipt));
    }
}
