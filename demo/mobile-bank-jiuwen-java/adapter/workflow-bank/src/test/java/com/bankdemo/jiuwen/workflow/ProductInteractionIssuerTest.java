package com.bankdemo.jiuwen.workflow;

import com.mobilebank.contract.ProductInteractionIssuer;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ProductInteractionIssuerTest {
    @Test void bindsTheActualReadonlyRecommendationProjection() {
        var issuer = ProductInteractionIssuer.fromConfiguration("mobile-bank-jiuwen-java", "jiuwen", "test", Base64.getEncoder().encodeToString(new byte[32]));
        var cards = WorkflowReadonlyCards.products(List.of(Map.of("product", "Product", "code", "P-001")));
        var output = issuer.attach(cards, "accepted-session", "accepted-turn", "WEALTH_RECOMMEND");
        var row = (Map<?, ?>) ((List<?>) output.get(0).get("products")).get(0);
        assertEquals("P-001", row.get("code"));
        assertTrue(((String) row.get("interaction")).startsWith("OBS_INTERACTION_BINDING_V2."));
        assertEquals(false, row.get("buyEnabled"));
    }
    @Test void signsRealProductRowsAndKeepsReplayStable() throws Exception {
        byte[] key = new byte[32]; Arrays.fill(key, (byte) 7);
        var issuer = ProductInteractionIssuer.fromConfiguration("mbank-demo", "mobile-ai-bank-agent", "spring", Base64.getEncoder().encodeToString(key));
        var cards = List.<Map<String,Object>>of(Map.of("kind", "products", "products", List.of(Map.of("name", "one", "code", "A"), Map.of("name", "two", "code", "B"))));
        var out = issuer.attach(cards, "session", "turn", "WEALTH_FILTER");
        var rows = (List<?>) out.get(0).get("products");
        String token = (String) ((Map<?,?>) rows.get(0)).get("interaction");
        assertEquals(token, ((Map<?,?>)((List<?>)issuer.attach(cards, "session", "turn", "WEALTH_FILTER").get(0).get("products")).get(0)).get("interaction"));
        assertNotEquals(token, ((Map<?,?>) rows.get(1)).get("interaction"));
        String[] parts = token.substring("OBS_INTERACTION_BINDING_V2.".length()).split("\\.");
        Mac mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(key, "HmacSHA256"));
        assertArrayEquals(mac.doFinal(parts[0].getBytes(StandardCharsets.US_ASCII)), Base64.getUrlDecoder().decode(parts[1]));
        var payload = new ObjectMapper().readTree(Base64.getUrlDecoder().decode(parts[0]));
        assertEquals("2", payload.path("schema").asText());
        assertEquals("mbank-demo", payload.path("systemKey").asText());
        assertEquals("mobile-ai-bank-agent", payload.path("producer").asText());
        assertEquals("session", payload.path("sessionId").asText());
        assertEquals("turn", payload.path("turnId").asText());
        assertEquals("WEALTH_PRODUCT", payload.path("cardType").asText());
        assertEquals(0, payload.path("position").asInt());
        assertEquals(300_000, payload.path("expiresAt").asLong() - payload.path("issuedAt").asLong());
        assertFalse(payload.path("searchId").asText().isBlank());
        assertFalse(payload.path("exposureId").asText().isBlank());
        assertFalse(((Map<?,?>)((List<?>)cards.get(0).get("products")).get(0)).containsKey("interaction"));
    }
    @Test void absentWeakOrForeignInputsDoNotCreateBindings() {
        assertNull(ProductInteractionIssuer.fromConfiguration("s", "p", "k", null));
        assertNull(ProductInteractionIssuer.fromConfiguration("s", "p", "k", "bad"));
        var issuer = ProductInteractionIssuer.fromConfiguration("s", "p", "k", Base64.getEncoder().encodeToString(new byte[32]));
        var cards = List.<Map<String,Object>>of(Map.of("kind", "account", "products", List.of(Map.of("code", "A"))));
        assertEquals(cards, issuer.attach(cards, "session", "turn", "WEALTH_FILTER"));
        assertEquals(cards, issuer.attach(cards, "session", null, "WEALTH_FILTER"));
    }
    @Test void interpretationStripsUpstreamBinding() {
        var issuer = ProductInteractionIssuer.fromConfiguration(
                "system", "producer", "key", Base64.getEncoder().encodeToString(new byte[32]));
        var card = Map.<String, Object>of("kind", "products",
                "products", List.of(Map.of("code", "A", "interaction", "upstream")));
        var result = issuer.attach(List.of(card), "session", "turn", "WEALTH_INTERPRET");
        var row = (Map<?, ?>) ((List<?>) result.get(0).get("products")).get(0);
        assertEquals(Map.of("code", "A"), row);
    }
}
