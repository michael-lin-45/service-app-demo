package com.bankdemo.jiuwen.workflow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Display cards from the final read-only plan result, without a trusted interaction identity. */
final class WorkflowReadonlyCards {
    private WorkflowReadonlyCards() {
    }

    static List<Map<String, Object>> from(String plan, Object output) {
        if (!(output instanceof Map<?, ?> end) || !(end.get("result") instanceof Map<?, ?> envelope)
                || !"0".equals(String.valueOf(envelope.get("errCode")))
                || !(envelope.get("data") instanceof Map<?, ?> data) || !"COMPLETED".equals(data.get("status"))) {
            return List.of();
        }
        return switch (plan) {
            case BankWorkflowPlans.BALANCE -> account(data);
            case BankWorkflowPlans.WEALTH -> products(data.get("recommendations"));
            case BankWorkflowPlans.PRODUCT -> ProductInterpretationPresentation.cards(data);
            default -> List.of();
        };
    }

    private static List<Map<String, Object>> account(Map<?, ?> data) {
        String label = text(data, "account");
        String balance = text(data, "balance");
        String currency = text(data, "currency");
        if (!BankWorkflowBalanceTool.SOURCE_TOOL.equals(data.get("sourceTool"))
                || label == null || balance == null || currency == null) {
            return List.of();
        }
        var account = new LinkedHashMap<String, Object>(Map.of("accountLabel", label, "currency", currency, "available", balance));
        copy(account, "total", text(data, "totalBalance"));
        return List.of(Map.of("kind", "account", "title", label, "account", Map.copyOf(account)));
    }

    static List<Map<String, Object>> products(Object value) {
        if (!(value instanceof List<?> rows) || rows.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> products = new ArrayList<>();
        for (Object row : rows) {
            if (!(row instanceof Map<?, ?> item)) {
                return List.of();
            }
            String name = text(item, "product");
            String code = text(item, "code");
            if (name == null || code == null) {
                return List.of();
            }
            Map<String, Object> product = new LinkedHashMap<>();
            product.put("name", name);
            product.put("code", code);
            // These read-only results have no independently authorized purchase entry.
            product.put("buyEnabled", false);
            copy(product, "riskLevel", text(item, "risk"));
            copy(product, "riskLabel", text(item, "riskLabel"));
            copy(product, "type", text(item, "type"));
            copy(product, "term", text(item, "term"));
            copy(product, "nav", text(item, "nav"));
            copy(product, "yieldText", text(item, "annualRate"));
            copy(product, "yieldText", text(item, "yieldText"));
            copy(product, "minInvest", text(item, "minInvest"));
            copy(product, "fee", text(item, "fee"));
            copy(product, "assets", text(item, "assets"));
            String amount = text(item, "minAmount");
            String currency = text(item, "currency");
            if (!product.containsKey("minInvest") && amount != null && currency != null) {
                product.put("minInvest", amount + " " + currency);
            }
            products.add(Map.copyOf(product));
        }
        return List.of(Map.of("kind", "products", "products", List.copyOf(products)));
    }

    /** L2 may expose purchase only when the authenticated shared catalog supplied it. */
    static List<Map<String, Object>> filterCards(Object output) {
        if (!(output instanceof Map<?, ?> end) || !(end.get("result") instanceof Map<?, ?> envelope)
                || !"0".equals(String.valueOf(envelope.get("errCode")))
                || !(envelope.get("data") instanceof Map<?, ?> data)
                || !"COMPLETED".equals(data.get("status"))
                || !("MockBankingService.wealthFilter+SharedProductCatalogReader".equals(data.get("source"))
                    || LocalProductServices.RECOMMENDATION_SOURCE.equals(data.get("source")))
                || !(data.get("recommendations") instanceof List<?> source)) return List.of();
        var cards = products(source);
        if (cards.isEmpty()) return cards;
        var mapped = (List<?>) cards.get(0).get("products");
        if (mapped.size() != source.size()) return List.of();
        var rows = new ArrayList<Map<String,Object>>();
        for (int i = 0; i < source.size(); i++) {
            if (!(source.get(i) instanceof Map<?,?> original)
                    || !(original.get("purchaseCapability") instanceof String capability)
                    || !java.util.Set.of("PURCHASABLE", "DISPLAY_ONLY", "OFF_SALE", "NEED_CHOICE", "NOT_SUPPORTED_ONLINE").contains(capability)
                    || !(original.get("buyEnabled") instanceof Boolean enabled)
                    || (enabled && !"PURCHASABLE".equals(capability))) return List.of();
            Map<String,Object> row = new LinkedHashMap<>();
            ((Map<?,?>) mapped.get(i)).forEach((key, value) -> row.put(String.valueOf(key), value));
            row.put("purchaseCapability", capability); row.put("buyEnabled", enabled);
            rows.add(Map.copyOf(row));
        }
        return List.of(Map.of("kind", "products", "products", List.copyOf(rows)));
    }

    private static String text(Map<?, ?> source, String key) {
        return source.get(key) instanceof String s && !s.isBlank() ? s : null;
    }

    private static void copy(Map<String, Object> product, String field, String value) {
        if (value != null) {
            product.put(field, value);
        }
    }
}
