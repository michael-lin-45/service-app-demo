package com.bankdemo.jiuwen.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class SharedProductRecommendationClientTest {
    private static final String TOKEN = "test-ingest-token-000000000000";

    @Test
    void hitSendsOnlyAvailableFiltersAndPreservesSpringCatalogFields() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        var server = server(200, """
                {"status":"COMPLETED","source":"SpringProductCatalog","catalogVersion":"spring-catalog-v4",
                 "recommendations":[{"code":"SPRING-PARITY-01","name":"稳健理财甲","riskLevel":"R2",
                 "riskLabel":"中低风险","yieldText":"3.5%","term":"灵活申赎","minInvest":"100.00 CNY",
                 "fee":"0.1%","assets":"国债"}]}
                """, requestBody, authorization);
        try {
            var client = client(server);
            Map<String, Object> result = client.recommend(Map.of("query", "推荐稳健型理财产品", "risk", "稳健"));
            Map<String, Object> data = asStringMap(result.get("data"));
            assertThat(data).containsEntry("status", "COMPLETED")
                    .containsEntry("source", "SpringProductCatalog")
                    .containsEntry("catalogVersion", "spring-catalog-v4");
            Map<String, Object> row = asStringMap(((List<?>) data.get("recommendations")).get(0));
            assertThat(row).containsEntry("code", "SPRING-PARITY-01")
                    .containsEntry("name", "稳健理财甲")
                    .containsEntry("product", "稳健理财甲")
                    .containsEntry("risk", "R2")
                    .containsEntry("annualRate", "3.5%")
                    .containsEntry("minInvest", "100.00 CNY")
                    .containsEntry("fee", "0.1%")
                    .containsEntry("assets", "国债");
            var request = new ObjectMapper().readTree(requestBody.get());
            assertThat(request.path("query").asText()).isEqualTo("推荐稳健型理财产品");
            assertThat(request.path("risk").asText()).isEqualTo("稳健");
            assertThat(request.has("productType")).isFalse();
            assertThat(request.has("focusArea")).isFalse();
            assertThat(authorization.get()).isEqualTo("Bearer " + TOKEN);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void emptyResultRemainsEmptyAndDoesNotInventADefaultRisk() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        var server = server(200, """
                {"status":"EMPTY","source":"SpringProductCatalog","catalogVersion":"spring-catalog-v4",
                 "recommendations":[]}
                """, requestBody, new AtomicReference<>());
        try {
            Map<String, Object> result = client(server)
                    .recommend(Map.of("query", "推荐新能源产品", "focusArea", "新能源"));
            Map<String, Object> data = asStringMap(result.get("data"));
            assertThat(data).containsEntry("status", "EMPTY")
                    .containsEntry("source", "SpringProductCatalog")
                    .containsEntry("catalogVersion", "spring-catalog-v4")
                    .containsEntry("recommendations", List.of());
            var request = new ObjectMapper().readTree(requestBody.get());
            assertThat(request.path("focusArea").asText()).isEqualTo("新能源");
            assertThat(request.has("risk")).isFalse();
            assertThat(request.has("productType")).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void serviceFailureIsUnavailableAndCannotBeConvertedToEmpty() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        var server = server(503, "service unavailable", requestBody, new AtomicReference<>());
        try {
            Map<String, Object> result = client(server).recommend(Map.of("query", "推荐稳健型理财产品"));
            Map<String, Object> data = asStringMap(result.get("data"));
            assertThat(data).containsEntry("status", "UNAVAILABLE")
                    .containsEntry("errorCode", "HTTP_STATUS_503")
                    .containsEntry("recommendations", List.of())
                    .doesNotContainKeys("source", "catalogVersion");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void malformedCatalogResponseIsUnavailable() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        var server = server(200, """
                {"status":"COMPLETED","source":"SpringProductCatalog","catalogVersion":"spring-catalog-v4",
                 "recommendations":[{"name":"missing-code","riskLevel":"R2"}]}
                """, requestBody, new AtomicReference<>());
        try {
            Map<String, Object> result = client(server).recommend(Map.of("query", "推荐稳健型理财产品"));
            assertThat(asStringMap(result.get("data"))).containsEntry("status", "UNAVAILABLE")
                    .containsEntry("errorCode", "INVALID_RESPONSE");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void forwardsOnlyCompleteConsistentCatalogCapability() throws Exception {
        var variants = List.of(
                Map.of("purchaseCapability", "PURCHASABLE", "buyEnabled", true),
                Map.of("purchaseCapability", "PURCHASABLE", "buyEnabled", false),
                Map.of("purchaseCapability", "DISPLAY_ONLY", "buyEnabled", false),
                Map.of("purchaseCapability", "DISPLAY_ONLY", "buyEnabled", true),
                Map.of("purchaseCapability", "UNKNOWN", "buyEnabled", false),
                Map.of("purchaseCapability", "PURCHASABLE", "buyEnabled", "true"),
                Map.of("purchaseCapability", "PURCHASABLE"),
                Map.of("buyEnabled", true));
        for (int i = 0; i < variants.size(); i++) {
            Map<String, Object> product = new java.util.LinkedHashMap<>(variants.get(i));
            product.put("code", "HTF-WJ"); product.put("name", "product");
            String body = new ObjectMapper().writeValueAsString(Map.of("status", "COMPLETED",
                    "source", "MockBankingService.wealthFilter+SharedProductCatalogReader", "catalogVersion", "v1", "recommendations", List.of(product)));
            var server = server(200, body, new AtomicReference<>(), new AtomicReference<>());
            try {
                var result = client(server).recommend(Map.of("query", "fund"));
                var data = asStringMap(result.get("data"));
                assertThat(data).containsEntry("status", "COMPLETED");
                var row = asStringMap(((List<?>) data.get("recommendations")).get(0));
                assertThat(row).containsEntry("code", "HTF-WJ").containsEntry("product", "product");
                if (i < 3) {
                    assertThat(row).containsEntry("purchaseCapability", variants.get(i).get("purchaseCapability"))
                            .containsEntry("buyEnabled", variants.get(i).get("buyEnabled"));
                } else {
                    assertThat(row).doesNotContainKeys("purchaseCapability", "buyEnabled");
                }
                Object normalized = new BankWorkflowComponents("normalize_products").invoke(
                        Map.of("raw", result), (com.openjiuwen.core.session.NodeSessionApi) null, null);
                Object filtered = new BankWorkflowComponents("filter_risk").invoke(
                        Map.of("catalog", normalized, "risk", "R2"), (com.openjiuwen.core.session.NodeSessionApi) null, null);
                Object formatted = new BankWorkflowComponents("format_products").invoke(
                        Map.of("filtered", filtered), (com.openjiuwen.core.session.NodeSessionApi) null, null);
                var cards = WorkflowReadonlyCards.filterCards(Map.of("result", formatted));
                if (i < 3) {
                    assertThat(cards).hasSize(1);
                    var projected = asStringMap(((List<?>) cards.get(0).get("products")).get(0));
                    assertThat(projected).containsEntry("code", "HTF-WJ")
                            .containsEntry("buyEnabled", variants.get(i).get("buyEnabled"));
                } else assertThat(cards).isEmpty();
            } finally { server.stop(0); }
        }
    }

    private static Map<String, Object> asStringMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            throw new AssertionError("Expected object map");
        }
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new AssertionError("Expected string map keys");
            }
            result.put(key, entry.getValue());
        }
        return result;
    }

    private static SharedProductRecommendationClient client(com.sun.net.httpserver.HttpServer server) {
        return SharedProductRecommendationClient.fromKnowledgeBinding("http://127.0.0.1:"
                + server.getAddress().getPort() + "/internal/bank/product-knowledge", TOKEN);
    }

    private static com.sun.net.httpserver.HttpServer server(int status, String body,
            AtomicReference<String> requestBody, AtomicReference<String> authorization) throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/bank/wealth-recommendations", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (var response = exchange.getResponseBody()) {
                response.write(bytes);
            }
        });
        server.start();
        return server;
    }
}
