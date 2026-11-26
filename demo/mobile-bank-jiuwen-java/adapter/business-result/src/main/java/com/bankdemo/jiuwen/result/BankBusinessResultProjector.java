/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.bankdemo.jiuwen.result;

import com.openjiuwen.service.spec.dto.BusinessOperationResult;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Projects a <b>real tool execution result</b> into an immutable business operation record.
 *
 * <p>Trust boundary: only the actual tool execution exit may call this. Model output,
 * metadata, spans and logs are never accepted as a result.</p>
 *
 * <p>Rules:</p>
 * <ul>
 *   <li>unregistered tool / non-{@code Map} result ⇒ no projection;</li>
 *   <li>{@code ok=false} conflict ⇒ no projection;</li>
 *   <li>{@code status} must be exactly {@code COMPLETED};</li>
 *   <li>every required field present and non-null; numeric fields must be finite numbers
 *       (a string amount, NaN or Infinity is rejected, while a legal {@code 0} passes);</li>
 *   <li>the receipt is built from a <b>field whitelist</b> — account names, recipients and
 *       raw tool text never reach it (79 §7.1).</li>
 * </ul>
 *
 * @since 0.1.17
 */
public final class BankBusinessResultProjector {

    /** Guard for decimal precision of money-like values. */
    private static final int MAX_SCALE = 8;
    private final boolean recommendationEnabled;

    public BankBusinessResultProjector() { this(false); }

    public BankBusinessResultProjector(boolean recommendationEnabled) {
        this.recommendationEnabled = recommendationEnabled;
    }

    boolean isRegistered(String toolName) {
        return BankBusinessResultBindings.find(toolName, recommendationEnabled).isPresent();
    }

    /**
     * Project one real tool execution.
     *
     * @param operationId      server-generated operation id
     * @param toolCallId       actual tool-call id
     * @param attempt          real attempt number from the execution record
     * @param toolName         actual tool name
     * @param actualToolResult the object the tool actually returned
     * @return projection when the result is trustworthy and complete
     */
    public Optional<BusinessOperationResult> fromExecutedTool(
            String operationId,
            String toolCallId,
            int attempt,
            String toolName,
            Object actualToolResult) {
        return fromExecutedTool(operationId, toolCallId, attempt, toolName, actualToolResult, null, null);
    }

    /**
     * Project one real tool execution, attaching the confirmation metadata observed for the
     * same operation.
     *
     * <p>A confirmed decision is metadata, not a success: the outcome still comes from the
     * actual tool result. A rejection never reaches this method because the tool did not run.</p>
     *
     * @param operationId           server-generated operation id
     * @param toolCallId            actual tool-call id
     * @param attempt               real attempt number from the execution record
     * @param toolName              actual tool name
     * @param actualToolResult      the object the tool actually returned
     * @param confirmationDecision  observed confirmation decision, or {@code null}
     * @param confirmationWaitMs    real confirmation wait, or {@code null}
     * @return projection when the result is trustworthy and complete
     */
    public Optional<BusinessOperationResult> fromExecutedTool(
            String operationId,
            String toolCallId,
            int attempt,
            String toolName,
            Object actualToolResult,
            String confirmationDecision,
            Long confirmationWaitMs) {

        Optional<BankBusinessResultBindings.OperationBinding> binding =
                BankBusinessResultBindings.find(toolName, recommendationEnabled);
        if (binding.isEmpty()) {
            return Optional.empty();
        }
        if (!(actualToolResult instanceof Map<?, ?> result)) {
            return Optional.empty();
        }
        if (Boolean.FALSE.equals(result.get("ok"))) {
            // 真实工具失败的合法形状：精确 Boolean.FALSE + 非空 String code。
            // 失败不产生成功回执，用合同允许的空回执表示；码来源是工具自身的 code。
            Object code = result.get("code");
            if (code instanceof String text && !text.isBlank()) {
                return Optional.of(new BusinessOperationResult(
                        operationId,
                        toolCallId,
                        attempt,
                        toolName,
                        BankBusinessResultBindings.OUTCOME_FAILED,
                        text,
                        BankBusinessResultBindings.CODE_SOURCE_TOOL_CODE,
                        confirmationDecision,
                        confirmationWaitMs,
                        null,
                        Map.of()));
            }
            return Optional.empty();
        }
        Object status = result.get("status");
        if (!BankBusinessResultBindings.STATUS_COMPLETED.equals(status)) {
            return Optional.empty();
        }

        BankBusinessResultBindings.OperationBinding bound = binding.get();
        for (String field : bound.requiredFields()) {
            if (result.get(field) == null) {
                return Optional.empty();
            }
        }
        for (String field : bound.numericFields()) {
            if (!isFiniteNumber(result.get(field))) {
                return Optional.empty();
            }
        }
        if (BankBusinessResultBindings.SHARED_PRODUCT_KNOWLEDGE.equals(toolName) && !validProductExplanation(result)) {
            return Optional.empty();
        }

        Map<String, Object> receipt = new LinkedHashMap<>();
        if (BankBusinessResultBindings.RECOMMEND_WEALTH.equals(toolName)) {
            if (!(result.get("recommendations") instanceof java.util.List<?> items) || items.size() > 32
                    || items.stream().anyMatch(item -> !validRecommendation(item))) return Optional.empty();
            receipt.put("recommendation_count", items.size());
        }
        for (String field : bound.receiptFields()) {
            receipt.put(field, result.get(field));
        }

        return Optional.of(new BusinessOperationResult(
                operationId,
                toolCallId,
                attempt,
                toolName,
                BankBusinessResultBindings.STATUS_COMPLETED,
                String.valueOf(status),
                BankBusinessResultBindings.CODE_SOURCE_TOOL_STATUS,
                confirmationDecision,
                confirmationWaitMs,
                bound.receiptKind(),
                receipt));
    }

    /**
     * Accept only finite numeric values with bounded scale; everything else (strings,
     * NaN, Infinity, over-precise decimals) is rejected so a malformed amount can never
     * look like a successful operation.
     */
    private static boolean validRecommendation(Object raw) {
        if (!(raw instanceof Map<?, ?> item)) return false;
        return boundedText(item.get("product"), 128) && boundedText(item.get("annualRate"), 32)
                && item.get("risk") instanceof String risk && java.util.Set.of("R1", "R2", "R3", "R4", "R5").contains(risk);
    }

    private static boolean validProductExplanation(Map<?, ?> result) {
        return "shared_product_knowledge".equals(result.get("sourceTool"))
                && "HIT".equals(result.get("retrievalOutcome"))
                && "HIT".equals(result.get("businessOutcome"))
                && "RAG_KNOWLEDGE_BASE".equals(result.get("evidenceSource"))
                && safeIdentifier(result.get("product_code"))
                && safeIdentifier(result.get("document_id"))
                && safeIdentifier(result.get("source_version"));
    }

    private static boolean safeIdentifier(Object raw) {
        return boundedText(raw, 128)
                && ((String) raw).codePoints().noneMatch(Character::isISOControl);
    }

    private static boolean boundedText(Object raw, int max) {
        return raw instanceof String text && !text.isBlank() && text.length() <= max;
    }

    private static boolean isFiniteNumber(Object value) {
        if (value instanceof Double d) {
            return Double.isFinite(d);
        }
        if (value instanceof Float f) {
            return Float.isFinite(f);
        }
        if (value instanceof BigDecimal bd) {
            return bd.scale() <= MAX_SCALE;
        }
        return value instanceof Integer || value instanceof Long
                || value instanceof Short || value instanceof Byte;
    }
}
