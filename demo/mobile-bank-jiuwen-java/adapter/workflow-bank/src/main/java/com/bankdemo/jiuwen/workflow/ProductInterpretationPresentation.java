package com.bankdemo.jiuwen.workflow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Displays the exact RAG document and the shared catalog capability for the same product. */
final class ProductInterpretationPresentation {
    private static final List<String> LABELS = List.of("产品名称", "产品编码", "产品类型", "投资方向", "风险等级",
            "风险标签", "年化收益", "投资期限", "费率", "起投金额", "底层资产");

    static Map<String, String> fields(String evidence, String expectedCode) {
        if (evidence == null || expectedCode == null) return Map.of();
        var fields = new LinkedHashMap<String, String>();
        for (String line : evidence.lines().toList()) {
            int colon = line.indexOf('：');
            if (colon < 0) colon = line.indexOf(':');
            if (colon < 1) continue;
            String label = line.substring(0, colon).strip();
            if (!LABELS.contains(label)) continue;
            String value = line.substring(colon + 1).strip();
            if (value.isBlank() || fields.putIfAbsent(label, value) != null) return Map.of();
        }
        if (!expectedCode.equals(fields.get("产品编码")) || !fields.keySet().containsAll(LABELS)) return Map.of();
        return Map.copyOf(fields);
    }

    static List<Map<String, Object>> cards(Map<?, ?> data) {
        if (!(data.get("catalogFields") instanceof Map<?, ?> facts)
                || !facts.keySet().containsAll(LABELS)) return List.of();
        String code = (String) facts.get("产品编码");
        var product = new LinkedHashMap<String, Object>();
        product.put("code", code); product.put("name", facts.get("产品名称"));
        product.put("type", facts.get("产品类型")); product.put("riskLevel", facts.get("风险等级"));
        product.put("riskLabel", facts.get("风险标签")); product.put("yieldText", facts.get("年化收益"));
        product.put("term", facts.get("投资期限")); product.put("minInvest", facts.get("起投金额"));
        product.put("fee", facts.get("费率")); product.put("assets", facts.get("底层资产"));
        var capability = data.get("purchaseCapability") instanceof String value ? purchaseCapability(value) : null;
        if (capability != null) {
            product.put("purchaseCapability", capability.name());
            product.put("purchaseCapabilityLabel", capability.label());
        }
        product.put("buyEnabled", capability == BankProductCatalog.PurchaseStatus.PURCHASABLE);
        var fields = new ArrayList<Map<String, Object>>();
        add(fields, "产品代码", code);
        add(fields, "产品类型", facts.get("产品类型") + "（" + facts.get("投资方向") + "方向）");
        add(fields, "风险等级", facts.get("风险等级") + "(" + facts.get("风险标签") + ")");
        add(fields, "年化收益率", facts.get("年化收益")); add(fields, "投资期限", facts.get("投资期限"));
        add(fields, "起购金额", facts.get("起投金额")); add(fields, "申购费率", facts.get("费率"));
        add(fields, "底层资产", facts.get("底层资产"));
        add(fields, "适合人群", suitable(String.valueOf(facts.get("风险等级")), String.valueOf(facts.get("投资期限"))));
        return List.of(Map.of("kind", "products", "products", List.of(Map.copyOf(product))),
                Map.of("kind", "spec", "title", "产品解读", "fields", List.copyOf(fields)));
    }

    static BankProductCatalog.PurchaseStatus purchaseCapability(String capability) {
        return switch (capability) {
            case "PURCHASABLE", "DISPLAY_ONLY", "OFF_SALE", "NEED_CHOICE", "NOT_SUPPORTED_ONLINE" ->
                    BankProductCatalog.PurchaseStatus.valueOf(capability);
            default -> null;
        };
    }

    private static void add(List<Map<String, Object>> fields, String label, Object value) {
        fields.add(Map.of("label", label, "value", value));
    }

    private static String suitable(String risk, String term) {
        String appetite = switch (risk) {
            case "R1" -> "追求本金安全、流动性好的保守型投资者";
            case "R2" -> "追求稳健收益、能承受极小波动的投资者";
            case "R3" -> "能承受一定净值波动、追求中等收益的投资者";
            case "R4" -> "风险承受能力较强、追求较高收益的投资者";
            default -> "风险承受能力强、追求高收益的进取型投资者";
        };
        if (term.contains("灵活")) return appetite + "，且对资金灵活性要求较高";
        if (term.contains("锁定")) return appetite + "，可接受" + term.replace("锁定", "") + "的资金占用";
        return appetite;
    }

    static String supplement(String evidence, String supplement) {
        int citation = evidence.indexOf("\n\n参考资料：");
        return citation < 0 ? evidence + "\n\n" + supplement
                : evidence.substring(0, citation) + "\n\n" + supplement + evidence.substring(citation);
    }
}
