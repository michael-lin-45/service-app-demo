package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.context.ModelContext;
import java.util.*;

/** Adapter-only read-only transformations. No fabricated products, receipts or financial transactions. */
final class BankWorkflowComponents extends WorkflowComponent {
    private final String action;
    BankWorkflowComponents(String action) {
        if (!Set.of("validate_account", "identity", "unsupported_account", "validate_risk", "unsupported_risk",
                "normalize_products", "filter_risk", "format_products").contains(action)) {
            throw new IllegalArgumentException("WORKFLOW_ACTION_UNKNOWN");
        }
        this.action = action;
    }

    public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
        Map<?,?> values = inputs instanceof Map<?,?> map ? map : Map.of();
        return switch (action) {
            case "validate_account" -> {
                String account = text(values.get("account"), "工资卡");
                boolean known = Set.of("工资卡", "储蓄卡", "当前账户", "默认").contains(account);
                yield Map.of("account", known ? account : "UNSUPPORTED", "classification", known ? "KNOWN" : "UNSUPPORTED");
            }
            case "validate_risk" -> {
                String risk = text(values.get("risk"), "R2").toUpperCase(Locale.ROOT);
                yield Map.of("risk", risk, "classification", Set.of("R2", "R3").contains(risk) ? "SUPPORTED" : "UNSUPPORTED");
            }
            case "unsupported_account" -> Map.of("code", "UNSUPPORTED_ACCOUNT", "message", "演示模式仅支持已登记的账户别名");
            case "unsupported_risk" -> Map.of("code", "UNSUPPORTED_RISK", "message", "该风险等级不在只读演示范围内");
            case "normalize_products" -> Map.of("products", actualProducts(values.get("raw")));
            case "filter_risk" -> {
                Object catalog = values.get("catalog");
                var products = findProducts(catalog);
                String risk = text(values.get("risk"), "R2");
                yield Map.of("products", products.stream().filter(row -> risk.equals(row.get("risk"))).toList());
            }
            case "format_products" -> {
                var products = findProducts(values);
                yield Map.of("errCode", 0, "data", Map.of("status", "COMPLETED", "recommendations", products,
                        "message", products.isEmpty() ? "没有符合所选风险等级的演示产品" : "只读演示产品"));
            }
            default -> inputs;
        };
    }

    private static String text(Object value, String fallback) {
        return value instanceof String string && !string.isBlank() ? string : fallback;
    }

    private static List<Map<String,Object>> actualProducts(Object raw) {
        if (!(raw instanceof Map<?,?> result) || !"0".equals(String.valueOf(result.get("errCode")))
                || !(result.get("data") instanceof Map<?,?> data) || !"COMPLETED".equals(data.get("status"))
                || !(data.get("recommendations") instanceof List<?> products)) {
            throw new IllegalStateException("PRODUCT_SOURCE_NOT_COMPLETED");
        }
        var normalized = new ArrayList<Map<String,Object>>();
        for (Object product : products) {
            if (!(product instanceof Map<?,?> row) || !(row.get("product") instanceof String)
                    || !(row.get("risk") instanceof String) || !(row.get("annualRate") instanceof String)) {
                throw new IllegalStateException("PRODUCT_SOURCE_INVALID");
            }
            normalized.add(Map.of("product", row.get("product"), "risk", row.get("risk"), "annualRate", row.get("annualRate")));
        }
        return List.copyOf(normalized);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String,Object>> findProducts(Object value) {
        if (value instanceof Map<?,?> map) {
            if (map.get("products") instanceof List<?> products) return (List<Map<String,Object>>) products;
            if (map.get("result") != null) return findProducts(map.get("result"));
            if (map.get("filtered") != null) return findProducts(map.get("filtered"));
        }
        throw new IllegalStateException("PRODUCT_PROJECTION_MISSING");
    }
}
