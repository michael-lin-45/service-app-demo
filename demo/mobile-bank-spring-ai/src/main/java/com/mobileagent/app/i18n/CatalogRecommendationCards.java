package com.mobileagent.app.i18n;

import com.mobileagent.app.mock.ProductCatalog;
import java.util.*;

/** Projects only already-selected codes from a single authoritative catalog snapshot. */
public final class CatalogRecommendationCards {
    private CatalogRecommendationCards() { }
    public static List<Map<String,Object>> from(List<String> selected, Collection<ProductCatalog.Product> catalog, String locale) {
        if (selected == null || selected.isEmpty() || catalog == null) return List.of();
        List<Map<String,Object>> rows = new ArrayList<>();
        for (String code : selected) {
            var matches = catalog.stream().filter(p -> p.code().equals(code)).toList();
            if (matches.size() != 1) return List.of();
            var product = matches.get(0);
            var view = ProductView.of(product, locale);
            var capability = ProductCatalog.capabilityOf(product);
            Map<String,Object> row = new LinkedHashMap<>();
            row.put("code", view.code()); row.put("name", view.name());
            put(row, "type", view.type()); put(row, "riskLevel", view.riskLevel());
            put(row, "riskLabel", view.riskLabel()); put(row, "yieldText", view.yieldText());
            put(row, "term", view.term()); put(row, "minInvest", view.minInvest());
            put(row, "fee", view.fee()); put(row, "assets", view.assets());
            row.put("buyEnabled", capability == ProductCatalog.PurchaseCapability.PURCHASABLE);
            if (capability != null) {
                row.put("purchaseCapability", capability.name());
                row.put("purchaseCapabilityLabel", capability.label(locale));
            }
            rows.add(Map.copyOf(row));
        }
        return List.of(Map.of("kind", "products", "products", List.copyOf(rows)));
    }
    private static void put(Map<String,Object> map, String key, String value) {
        if (value != null && !value.isBlank()) map.put(key, value);
    }
}
