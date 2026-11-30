package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.i18n.CatalogRecommendationCards;
import com.mobileagent.app.rag.adapter.SharedProductCatalogReader;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;

class RecommendationCardsSourceTest {
    @Test void realFilterNodeCarriesOnlyItsServerSelectedCatalogProduct() {
        var service = new MockBankingService();
        var graph = new WealthFilterGraphConfig(null, null, service, null, null, null, new SharedProductCatalogReader());
        var state = new OverAllState(Map.of("wealthFilter_riskLevel", "稳健", "wealthFilter_productType", "基金", "wealthFilter_focusArea", "全部"));
        Map<?,?> output = ReflectionTestUtils.invokeMethod(graph, "executeWealthFilterNode", state);
        var cards = (List<?>) output.get("__readonlyCards");
        var row = (Map<?,?>) ((List<?>) ((Map<?,?>) cards.get(0)).get("products")).get(0);
        assertEquals("HTF-WJ", row.get("code"));
        assertTrue(String.valueOf(output.get("_outputContent")).contains("汇添富稳健债券"));
        assertEquals(com.mobileagent.app.mock.ProductCatalog.capabilityOf("HTF-WJ") == com.mobileagent.app.mock.ProductCatalog.PurchaseCapability.PURCHASABLE, row.get("buyEnabled"));
        var issuer = com.mobileagent.app.observability.ProductInteractionIssuer.fromConfiguration("mbank-demo", "mobile-ai-bank-agent", "key", Base64.getEncoder().encodeToString(new byte[32]));
        @SuppressWarnings("unchecked") var bound = issuer.attach((List<Map<String,Object>>) cards, "session", "turn", "WEALTH_FILTER");
        assertTrue(String.valueOf(((Map<?,?>)((List<?>)bound.get(0).get("products")).get(0)).get("interaction")).startsWith("OBS_INTERACTION_BINDING_V2."));
    }
    @Test void unknownOrMissingSelectedIdentityIsNoData() {
        var catalog = new SharedProductCatalogReader().snapshot().products();
        assertTrue(CatalogRecommendationCards.from(List.of("forged-code"), catalog, "zh-CN").isEmpty());
        assertTrue(CatalogRecommendationCards.from(List.of(), catalog, "zh-CN").isEmpty());
        var result = new MockBankingService().wealthFilter("稳健", "理财", "不存在的投向", "zh-CN");
        assertTrue(result.selectedCodes().isEmpty());
        assertTrue(result.cards().isEmpty());
    }
}
