/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.bankdemo.jiuwen.result;

import com.openjiuwen.example.bankintent.agent.BankTools;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Registry of bank tools that may produce a trusted business projection.
 *
 * <p>Only tools listed here can ever become {@code AVAILABLE}. Receipts are built from a
 * <b>field whitelist</b>: the raw tool result is never copied wholesale, so account names,
 * recipients and other raw fields cannot leak into a receipt (79 §7.1).</p>
 *
 * <p>Receipt kinds are closed; recommendation V1 additionally requires deployment opt-in. A tool that has no approved
 * kind simply does not produce a projection rather than inventing a new kind.</p>
 *
 * @since 0.1.17
 */
public final class BankBusinessResultBindings {

    /** Result code source when the code is the tool's own {@code status} value. */
    public static final String CODE_SOURCE_TOOL_STATUS = "TOOL_STATUS";

    /** Result code source when the code is the tool's own failure {@code code}. */
    public static final String CODE_SOURCE_TOOL_CODE = "TOOL_CODE";

    /** Result code source when the code is the original confirmation status. */
    public static final String CODE_SOURCE_CONFIRMATION_STATUS = "CONFIRMATION_STATUS";

    /** Tool-reported completion status. */
    public static final String STATUS_COMPLETED = "COMPLETED";

    /** Business outcome of a real tool failure. */
    public static final String OUTCOME_FAILED = "FAILED";

    /** Business outcome of a real confirmation cancellation (never a runtime cancel). */
    public static final String OUTCOME_CANCELLED = "CANCELLED";

    /** Approved receipt kind for read-only balance results. */
    public static final String RECEIPT_DEMO_QUERY_RESULT = "DEMO_QUERY_RESULT";

    /** Approved receipt kind for simulated funds operations (transfer / purchase). */
    public static final String RECEIPT_DEMO_SIMULATION_RESULT = "DEMO_SIMULATION_RESULT";

    /**
     * One tool binding.
     *
     * @param toolName       registered tool name
     * @param receiptKind    one of the approved {@code RECEIPT_*} constants
     * @param requiredFields return fields that must be present and non-null
     * @param numericFields  subset of required fields that must be finite numbers
     * @param receiptFields  whitelist copied into the receipt (never the whole result)
     */
    public record OperationBinding(
            String toolName,
            String receiptKind,
            List<String> requiredFields,
            List<String> numericFields,
            List<String> receiptFields
    ) {

        public OperationBinding {
            if (toolName == null || toolName.isBlank()) {
                throw new IllegalArgumentException("toolName must not be blank");
            }
            if (!RECEIPT_DEMO_QUERY_RESULT.equals(receiptKind)
                    && !RECEIPT_DEMO_SIMULATION_RESULT.equals(receiptKind)
                    && !RECEIPT_DEMO_PRODUCT_EXPLANATION_RESULT_V1.equals(receiptKind)
                    && !"DEMO_RECOMMENDATION_RESULT_V1".equals(receiptKind)) {
                throw new IllegalArgumentException("receiptKind is not an approved value: " + receiptKind);
            }
            requiredFields = requiredFields == null ? List.of() : List.copyOf(requiredFields);
            numericFields = numericFields == null ? List.of() : List.copyOf(numericFields);
            receiptFields = receiptFields == null ? List.of() : List.copyOf(receiptFields);
            if (!requiredFields.containsAll(numericFields)) {
                throw new IllegalArgumentException("numeric fields must also be required: " + toolName);
            }
            if (!requiredFields.containsAll(receiptFields)) {
                throw new IllegalArgumentException("receipt fields must also be required: " + toolName);
            }
        }
    }

    /** V1 never carries products, rates or recommendation quality. */
    public static final String RECEIPT_DEMO_RECOMMENDATION_RESULT_V1 = "DEMO_RECOMMENDATION_RESULT_V1";
    /** One actual product knowledge document, without retrieved prose or catalog facts. */
    public static final String RECEIPT_DEMO_PRODUCT_EXPLANATION_RESULT_V1 = "DEMO_PRODUCT_EXPLANATION_RESULT_V1";
    static final String RECOMMEND_WEALTH = "recommend_wealth";
    /** Read-only source invocation used by the product explanation workflow. */
    public static final String SHARED_PRODUCT_KNOWLEDGE = "shared_product_knowledge";
    private static final OperationBinding RECOMMENDATION = new OperationBinding(
            RECOMMEND_WEALTH, RECEIPT_DEMO_RECOMMENDATION_RESULT_V1,
            List.of("recommendations"), List.of(), List.of());
    private static final OperationBinding PRODUCT_EXPLANATION = new OperationBinding(
            SHARED_PRODUCT_KNOWLEDGE, RECEIPT_DEMO_PRODUCT_EXPLANATION_RESULT_V1,
            List.of("sourceTool", "retrievalOutcome", "businessOutcome", "evidenceSource",
                    "product_code", "document_id", "source_version"),
            List.of(), List.of("product_code", "document_id", "source_version"));

    private static final Map<String, OperationBinding> BINDINGS;

    static {
        Map<String, OperationBinding> map = new LinkedHashMap<>();
        // Balance: receipt carries only balance + currency — never the account name.
        map.put(BankTools.BALANCE, new OperationBinding(
                BankTools.BALANCE, RECEIPT_DEMO_QUERY_RESULT,
                List.of("balance", "currency"),
                List.of("balance"),
                List.of("balance", "currency")));
        // Transfer: receipt carries only amount + currency + transferId — never the recipient.
        map.put(BankTools.TRANSFER, new OperationBinding(
                BankTools.TRANSFER, RECEIPT_DEMO_SIMULATION_RESULT,
                List.of("amount", "currency", "transferId"),
                List.of("amount"),
                List.of("amount", "currency", "transferId")));
        // Purchase: receipt carries only amount + currency + purchaseId — never the product text.
        map.put(BankTools.WEALTH_PURCHASE, new OperationBinding(
                BankTools.WEALTH_PURCHASE, RECEIPT_DEMO_SIMULATION_RESULT,
                List.of("amount", "currency", "purchaseId"),
                List.of("amount"),
                List.of("amount", "currency", "purchaseId")));
        map.put(SHARED_PRODUCT_KNOWLEDGE, PRODUCT_EXPLANATION);
        BINDINGS = Map.copyOf(map);
    }

    private BankBusinessResultBindings() {
    }

    /**
     * Find the binding of a tool.
     *
     * @param toolName actual tool name
     * @return binding when registered
     */
    public static Optional<OperationBinding> find(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(BINDINGS.get(toolName));
    }

    /**
     * @param toolName actual tool name
     * @return whether the tool may produce a projection
     */
    static Optional<OperationBinding> find(String toolName, boolean recommendationEnabled) {
        return recommendationEnabled && RECOMMEND_WEALTH.equals(toolName)
                ? Optional.of(RECOMMENDATION) : find(toolName);
    }

    static Set<String> registeredTools(boolean recommendationEnabled) {
        if (!recommendationEnabled) return registeredTools();
        Set<String> names = new java.util.HashSet<>(registeredTools());
        names.add(RECOMMEND_WEALTH);
        return Set.copyOf(names);
    }

    public static boolean isRegistered(String toolName) {
        return find(toolName).isPresent();
    }

    /** @return all registered tool names (read-only) */
    public static Set<String> registeredTools() {
        return BINDINGS.keySet();
    }
}
