package com.bankdemo.jiuwen.workflow;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RecommendationSourceCardsTest {
    private static Map<String,Object> envelope(Map<String,Object> row, String status, String source) {
        return Map.of("errCode", 0, "data", Map.of("status", status, "source", source, "recommendations", List.of(row)));
    }
    @Test void actualNormalizationAndFormattingCarryTheSameCatalogIdentity() {
        checkProductSource("MockBankingService.wealthFilter+SharedProductCatalogReader");
        checkProductSource(LocalProductServices.RECOMMENDATION_SOURCE);
    }
    private void checkProductSource(String source) {
        var row = Map.<String,Object>of("code", "HTF-WJ", "name", "product", "riskLevel", "R2", "purchaseCapability", "PURCHASABLE", "buyEnabled", true);
        var raw = envelope(row, "COMPLETED", source);
        Object normalized = new BankWorkflowComponents("normalize_products").invoke(Map.of("raw", raw), (com.openjiuwen.core.session.NodeSessionApi) null, null);
        Object filtered = new BankWorkflowComponents("filter_risk").invoke(Map.of("catalog", normalized, "risk", "R2"), (com.openjiuwen.core.session.NodeSessionApi) null, null);
        Object formatted = new BankWorkflowComponents("format_products").invoke(Map.of("filtered", filtered), (com.openjiuwen.core.session.NodeSessionApi) null, null);
        var cards = WorkflowReadonlyCards.filterCards(Map.of("result", formatted));
        var product = (Map<?,?>) ((List<?>) cards.get(0).get("products")).get(0);
        assertEquals("HTF-WJ", product.get("code")); assertEquals(true, product.get("buyEnabled"));
        var issuer = com.mobilebank.contract.ProductInteractionIssuer.fromConfiguration("mobile-bank-jiuwen-java", "workflow", "key", Base64.getEncoder().encodeToString(new byte[32]));
        var bound = issuer.attach(cards, "session", "turn", "WEALTH_FILTER");
        assertTrue(String.valueOf(((Map<?,?>)((List<?>)bound.get(0).get("products")).get(0)).get("interaction")).startsWith("OBS_INTERACTION_BINDING_V2."));
    }
    @Test void missingForeignOrInconsistentAuthorityProducesNoCard() {
        var row = Map.<String,Object>of("product", "product", "code", "P-1", "purchaseCapability", "DISPLAY_ONLY", "buyEnabled", true);
        String source = "MockBankingService.wealthFilter+SharedProductCatalogReader";
        assertTrue(WorkflowReadonlyCards.filterCards(Map.of("result", envelope(row,"COMPLETED",source))).isEmpty());
        assertTrue(WorkflowReadonlyCards.filterCards(Map.of("result", envelope(row,"COMPLETED","foreign"))).isEmpty());
        assertTrue(WorkflowReadonlyCards.filterCards(Map.of("result", envelope(row,"WAITING_SOURCE",source))).isEmpty());
        assertTrue(WorkflowReadonlyCards.filterCards(Map.of("result", envelope(Map.of("product","x", "code","P"),"COMPLETED",source))).isEmpty());
    }

    @Test void aMalformedRowCannotShiftTheCapabilityOntoAnotherProduct() {
        var good = Map.of("code", "P-1", "name", "Product", "purchaseCapability", "PURCHASABLE", "buyEnabled", true);
        var bad = Map.of("name", "No code", "purchaseCapability", "PURCHASABLE", "buyEnabled", true);
        var output = Map.of("result", Map.of("errCode", 0, "data", Map.of(
                "status", "COMPLETED", "source", "MockBankingService.wealthFilter+SharedProductCatalogReader",
                "recommendations", List.of(good, bad))));
        assertTrue(WorkflowReadonlyCards.filterCards(output).isEmpty());
    }
}
