/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.bankdemo.jiuwen.result;

import com.openjiuwen.example.bankintent.agent.BankTools;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Registry of bank tools that may produce a trusted business projection.
 *
 * <p>Only tools listed here can ever become {@code AVAILABLE}. An unregistered
 * tool is never guessed: the projector returns empty and the caller records
 * {@code WAITING_SOURCE}.</p>
 *
 * <p>Required fields are <b>return-field</b> requirements (what the tool must
 * return), not operation requirements — the operation itself is implied by the
 * tool call.</p>
 *
 * @since 0.1.17
 */
public final class BankBusinessResultBindings {

    /** Result code source when the code is the tool's own {@code status} value. */
    public static final String CODE_SOURCE_TOOL_STATUS = "TOOL_STATUS";

    /** Tool-reported completion status. */
    public static final String STATUS_COMPLETED = "COMPLETED";

    /**
     * One tool binding.
     *
     * @param toolName       registered tool name
     * @param receiptKind    receipt kind recorded in the projection
     * @param requiredFields return fields that must be present and non-null
     */
    public record OperationBinding(String toolName, String receiptKind, List<String> requiredFields) {

        public OperationBinding {
            if (toolName == null || toolName.isBlank()) {
                throw new IllegalArgumentException("toolName must not be blank");
            }
            requiredFields = requiredFields == null ? List.of() : List.copyOf(requiredFields);
        }
    }

    private static final Map<String, OperationBinding> BINDINGS;

    static {
        Map<String, OperationBinding> map = new LinkedHashMap<>();
        map.put(BankTools.BALANCE, new OperationBinding(
                BankTools.BALANCE, "DEMO_QUERY_RESULT",
                List.of("account", "balance", "currency")));
        map.put(BankTools.TRANSFER, new OperationBinding(
                BankTools.TRANSFER, "DEMO_TRANSFER_RECEIPT",
                List.of("recipient", "amount", "currency", "transferId")));
        map.put(BankTools.WEALTH_PURCHASE, new OperationBinding(
                BankTools.WEALTH_PURCHASE, "DEMO_PURCHASE_RECEIPT",
                List.of("product", "amount", "currency", "purchaseId")));
        map.put(BankTools.WEALTH_RECOMMEND, new OperationBinding(
                BankTools.WEALTH_RECOMMEND, "DEMO_RECOMMENDATION",
                List.of("recommendations")));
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
    public static boolean isRegistered(String toolName) {
        return find(toolName).isPresent();
    }

    /** @return all registered tool names (read-only) */
    public static java.util.Set<String> registeredTools() {
        return BINDINGS.keySet();
    }
}
