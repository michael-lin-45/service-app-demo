package com.mobileagent.app.rag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.rag.adapter.SharedProductCatalogReader;
import com.mobileagent.app.rag.adapter.ProductCatalogRagKnowledgeService;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

class SharedProductKnowledgeControllerTest {
    private static final String TOKEN = "T".repeat(32);

    private SharedProductKnowledgeController controller;

    @BeforeEach
    void setUp() {
        controller = new SharedProductKnowledgeController(
                mock(RagKnowledgeService.class), new MockBankingService(), new SharedProductCatalogReader(), TOKEN);
    }

    @Test
    void interpretationPublishesCurrentPurchaseCapabilityForItsReviewedProduct() {
        var knowledge = mock(RagKnowledgeService.class);
        String name = ProductCatalog.find("519066").orElseThrow().name();
        when(knowledge.retrieve(name, "请解读")).thenReturn(ProductCatalogRagKnowledgeService.catalogFallbackOnly(name));
        controller = new SharedProductKnowledgeController(
                knowledge, new MockBankingService(), new SharedProductCatalogReader(), TOKEN);

        var response = controller.lookup(new SharedProductKnowledgeController.Lookup(name, "请解读"), authorizedLoopback());

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("519066", response.getHeaders().getFirst("X-Bank-Product-Code"));
        assertEquals("PURCHASABLE", response.getHeaders().getFirst("X-Bank-Purchase-Capability"));
    }

    @Test
    void returnsStructuredCatalogRecommendationFromSpringFilter() throws Exception {
        var request = authorizedLoopback();
        var response = controller.recommend(new SharedProductKnowledgeController.RecommendationLookup(
                "推荐稳健型理财产品", "稳健", "理财", "全部"), request);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        var body = response.getBody();
        assertNotNull(body);
        assertEquals("COMPLETED", body.status());
        assertEquals("MockBankingService.wealthFilter+SharedProductCatalogReader", body.source());
        assertEquals(RagEvidenceFormat.KNOWLEDGE_VERSION, body.catalogVersion());
        assertEquals(1, body.recommendations().size());

        var expected = ProductCatalog.find("稳利宝稳健版").orElseThrow();
        var actual = body.recommendations().get(0);
        assertEquals(expected.code(), actual.code());
        assertEquals(expected.name(), actual.name());
        assertEquals(expected.riskLevel(), actual.riskLevel());
        assertEquals(expected.riskLabel(), actual.riskLabel());
        assertEquals(expected.yieldText(), actual.yieldText());
        assertEquals(expected.term(), actual.term());
        assertEquals(expected.minInvest(), actual.minInvest());
        assertEquals(expected.fee(), actual.fee());
        assertEquals(expected.assets(), actual.assets());

        var json = new ObjectMapper().valueToTree(body);
        assertTrue(json.has("status"));
        assertTrue(json.has("source"));
        assertTrue(json.has("catalogVersion"));
        assertTrue(json.has("recommendations"));
        var recommendation = json.get("recommendations").get(0);
        for (String field : new String[]{"code", "name", "riskLevel", "riskLabel", "yieldText", "term",
                "minInvest", "fee", "assets"}) {
            assertTrue(recommendation.has(field), "missing response field: " + field);
        }
    }

    @Test
    void actualCandidateDatabaseProjectsWlbWjThroughRecommendationEndpoint() {
        String candidatePath = System.getProperty("shared.catalog.candidate.path", "");
        Assumptions.assumeTrue(!candidatePath.isBlank(), "candidate DB path is supplied by the isolated run");
        var reader = new SharedProductCatalogReader(Path.of(candidatePath));
        var expected = reader.findByCodeOrName("WLB-WJ").orElseThrow();
        controller = new SharedProductKnowledgeController(
                mock(RagKnowledgeService.class), new MockBankingService(), reader, TOKEN);

        var response = controller.recommend(new SharedProductKnowledgeController.RecommendationLookup(
                "推荐稳健型理财产品", "稳健", "理财", "全部"), authorizedLoopback());

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("demo-catalog-2026-11-25-v1", response.getBody().catalogVersion());
        assertEquals(1, response.getBody().recommendations().size());
        var actual = response.getBody().recommendations().get(0);
        assertEquals(expected.code(), actual.code());
        assertEquals(expected.name(), actual.name());
        assertEquals(expected.riskLevel(), actual.riskLevel());
        assertEquals(expected.yieldText(), actual.yieldText());
    }

    @Test
    void returnsEmptyOnlyAfterSpringFilterFindsNoCatalogProduct() {
        var response = controller.recommend(new SharedProductKnowledgeController.RecommendationLookup(
                "推荐不存在投向的理财产品", "稳健", "理财", "不存在的投向"), authorizedLoopback());

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("EMPTY", response.getBody().status());
        assertTrue(response.getBody().recommendations().isEmpty());
        assertFalse(response.getBody().catalogVersion().isBlank());
    }

    @Test
    void reportsUnavailableWhenFilteredProductCannotMapToSpringCatalog() {
        var banking = mock(MockBankingService.class);
        when(banking.wealthFilter("稳健", "理财", "全部", "zh-CN")).thenReturn(
                new MockBankingService.WealthFilterResult(true, "稳健", "理财", "全部",
                        "- 未登记产品: 不应回退到另一套目录", "synthetic contract negative"));
        controller = new SharedProductKnowledgeController(
                mock(RagKnowledgeService.class), banking, new SharedProductCatalogReader(), TOKEN);

        var response = controller.recommend(new SharedProductKnowledgeController.RecommendationLookup(
                "推荐稳健型理财产品", "稳健", "理财", "全部"), authorizedLoopback());

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("UNAVAILABLE", response.getBody().status());
        assertTrue(response.getBody().recommendations().isEmpty());
    }

    @Test
    void fundRecommendationMatchesLocalizedCustomerFlowAndCatalogIdentity() {
        String candidatePath = System.getProperty("shared.catalog.candidate.path", "");
        Assumptions.assumeTrue(!candidatePath.isBlank(), "isolated candidate DB required");
        var reader = new SharedProductCatalogReader(Path.of(candidatePath));
        var banking = new MockBankingService();
        controller = new SharedProductKnowledgeController(mock(RagKnowledgeService.class), banking, reader, TOKEN);
        var response = controller.recommend(new SharedProductKnowledgeController.RecommendationLookup(
                "基金", "稳健", "基金", "全部"), authorizedLoopback());
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("COMPLETED", response.getBody().status());
        assertEquals(1, response.getBody().recommendations().size());
        var expected = reader.findByCodeOrName("HTF-WJ").orElseThrow();
        assertEquals(expected.code(), response.getBody().recommendations().get(0).code());
        assertEquals(expected.riskLevel(), response.getBody().recommendations().get(0).riskLevel());
        assertTrue(banking.wealthFilter("稳健", "基金", "全部", "zh-CN").message().contains(expected.name()));
        assertFalse(response.getBody().recommendations().stream().anyMatch(p -> p.code().equals("JJ-HS300")));
    }

    @Test
    void rejectsRequestsOutsideLoopbackOrWithoutDedicatedToken() {
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.11");
        request.addHeader("Authorization", "Bearer " + TOKEN);
        var input = new SharedProductKnowledgeController.RecommendationLookup(
                "推荐稳健型理财产品", "稳健", "理财", "全部");

        assertEquals(HttpStatus.FORBIDDEN, controller.recommend(input, request).getStatusCode());

        request.setRemoteAddr("127.0.0.1");
        request.removeHeader("Authorization");
        assertEquals(HttpStatus.FORBIDDEN, controller.recommend(input, request).getStatusCode());
    }

    private static MockHttpServletRequest authorizedLoopback() {
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("Authorization", "Bearer " + TOKEN);
        return request;
    }
}
