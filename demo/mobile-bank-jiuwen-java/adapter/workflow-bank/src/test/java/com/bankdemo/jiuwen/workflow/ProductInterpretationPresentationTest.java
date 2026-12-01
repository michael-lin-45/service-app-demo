package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.session.NodeSessionApi;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ProductInterpretationPresentationTest {
    private static final String FACTS = """
            产品名称：共享源产品
            产品编码：519066
            产品类型：基金
            投资方向：全部
            风险等级：R2
            风险标签：中低风险
            年化收益：3.5%~4.5%
            投资期限：灵活申赎
            费率：0.12%
            起投金额：100元
            底层资产：蓝筹股+债券
            """;

    @Test void presentsSameNineFieldsFromTheRunDocumentWithoutSubtypeInference() {
        var facts = ProductInterpretationPresentation.fields(FACTS, "519066");
        var cards = ProductInterpretationPresentation.cards(Map.of("catalogFields", facts));
        assertEquals(2, cards.size());
        var fields = (List<Map<String, Object>>) cards.get(1).get("fields");
        assertEquals(9, fields.size());
        assertEquals("基金（全部方向）", fields.get(1).get("value"));
        assertTrue(fields.stream().anyMatch(f -> f.get("value").equals("追求稳健收益、能承受极小波动的投资者，且对资金灵活性要求较高")));
        var product = ((List<Map<String, Object>>) cards.get(0).get("products")).get(0);
        assertEquals("共享源产品", product.get("name"));
        assertEquals(false, product.get("buyEnabled"));
    }

    @Test void authenticatedExactCodeControlsBuyEntryThroughTheProductWorkflow() throws Exception {
        assertPurchaseEntry("519066", List.of("519066"), List.of("PURCHASABLE"), "PURCHASABLE", true);
        assertPurchaseEntry("006327", List.of("006327"), List.of("OFF_SALE"), "OFF_SALE", false);
        assertPurchaseEntry("GP-KJ-LT", List.of("GP-KJ-LT"), List.of("DISPLAY_ONLY"), "DISPLAY_ONLY", false);
        assertPurchaseEntry("P00001", List.of("P00001"), List.of("NOT_SUPPORTED_ONLINE"), "NOT_SUPPORTED_ONLINE", false);
        assertPurchaseEntry("519066", List.of(), List.of(), null, false);
        assertPurchaseEntry("519066", List.of("HTF-WJ"), List.of("PURCHASABLE"), null, false);
        assertPurchaseEntry("519066", List.of("519066"), List.of("PURCHASABLE", "PURCHASABLE"), null, false);
        assertPurchaseEntry("519066", List.of("519066"), List.of("UNKNOWN"), null, false);
    }

    private static void assertPurchaseEntry(String code, List<String> codeHeaders, List<String> capabilityHeaders,
                                            String capability, boolean buyEnabled) throws Exception {
        String name = BankProductCatalog.byCode(code).orElseThrow().name();
        String facts = FACTS.replace("共享源产品", name).replace("519066", code);
        String token = "T".repeat(32);
        byte[] body = new ObjectMapper().writeValueAsBytes(Map.of(
                "productName", name, "retrievalOutcome", "EMPTY", "businessOutcome", "FALLBACK_HIT",
                "knowledgeVersion", "catalog-v1", "evidenceSource", "PRODUCT_CATALOG", "evidenceText", facts,
                "references", List.of(Map.of("documentId", "product:" + code, "productCode", code,
                        "sourceVersion", "catalog-v1"))));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/bank/product-knowledge", exchange -> {
            try (exchange) {
                if (!("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                codeHeaders.forEach(value -> exchange.getResponseHeaders().add("X-Bank-Product-Code", value));
                capabilityHeaders.forEach(value -> exchange.getResponseHeaders().add("X-Bank-Purchase-Capability", value));
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/internal/bank/product-knowledge";
            var client = SharedProductKnowledgeClient.configured(endpoint, token);
            var select = new BankWorkflowComponents("select_product", null, client);
            var result = (Map<?, ?>) select.invoke(Map.of("product", code, "query", "请解读"),
                    (NodeSessionApi) null, null);
            var cards = WorkflowReadonlyCards.from(BankWorkflowPlans.PRODUCT, Map.of("result", result.get("sharedResult")));
            assertEquals(2, cards.size(), code);
            var product = (Map<?, ?>) ((List<?>) cards.get(0).get("products")).get(0);
            assertEquals(code, product.get("code"));
            assertEquals(capability, product.get("purchaseCapability"), code);
            assertEquals(buyEnabled, product.get("buyEnabled"), code);
        } finally {
            server.stop(0);
        }
    }

    @Test void missingDuplicateOrWrongProductEvidenceDoesNotCreateCards() {
        assertTrue(ProductInterpretationPresentation.fields(FACTS, "OTHER").isEmpty());
        assertTrue(ProductInterpretationPresentation.fields(FACTS + "产品类型：股票\n", "519066").isEmpty());
        assertTrue(ProductInterpretationPresentation.fields(FACTS.replace("费率：0.12%", ""), "519066").isEmpty());
        assertTrue(ProductInterpretationPresentation.cards(Map.of()).isEmpty());
    }

    @Test void supplementalTextPrecedesTheUnchangedOriginalFootnote() {
        String citation = "\n\n参考资料：version · product:519066 · source";
        assertEquals(FACTS + "\n\n补充" + citation,
                ProductInterpretationPresentation.supplement(FACTS + citation, "补充"));
    }
}
