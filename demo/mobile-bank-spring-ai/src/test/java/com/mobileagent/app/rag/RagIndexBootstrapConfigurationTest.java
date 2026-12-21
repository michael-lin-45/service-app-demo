package com.mobileagent.app.rag;

import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.rag.adapter.ProductCatalogDocumentSource;
import com.mobileagent.app.rag.adapter.ProductCatalogRagKnowledgeService;
import com.mobileagent.app.rag.adapter.SharedProductCatalogReader;
import com.mobileagent.app.rag.adapter.SimpleVectorStoreDocumentRetriever;
import com.mobileagent.app.rag.adapter.SimpleVectorStoreIndexManager;
import com.mobileagent.app.rag.config.RagRetrievalConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagIndexBootstrapConfigurationTest {
    private static final String BOOTSTRAP_PROPERTY = "rag.index-bootstrap-enabled";
    private static final String LOOPBACK_TEST_BINDING = "synthetic_test_binding_without_secret";

    @Test
    void missingFlagStillSubmitsIndexBuildOnReady() throws InterruptedException {
        assertReadySubmitsIndexBuild(Map.of());
    }

    @Test
    void explicitTrueStillSubmitsIndexBuildOnReady() throws InterruptedException {
        assertReadySubmitsIndexBuild(Map.of(BOOTSTRAP_PROPERTY, "true"));
    }

    @Test
    void explicitFalseKeepsCatalogRecommendationWithoutStartupBuild() {
        var probe = new IndexProbe();
        try (var context = application(Map.of(BOOTSTRAP_PROPERTY, "false"), probe)) {
            assertFalse(context.containsBean("ragIndexBootstrapListener"));
            publishReady(context);

            assertNotNull(context.getBean(ProductCatalogDocumentSource.class));
            assertNotNull(context.getBean(SimpleVectorStoreDocumentRetriever.class));
            assertNotNull(context.getBean(SimpleVectorStoreIndexManager.class));
            assertInstanceOf(ProductCatalogRagKnowledgeService.class, context.getBean(RagKnowledgeService.class));

            var request = new MockHttpServletRequest();
            request.setRemoteAddr("127.0.0.1");
            request.addHeader("Authorization", "Bearer " + LOOPBACK_TEST_BINDING);
            var controller = context.getBean(SharedProductKnowledgeController.class);
            var recommendation = controller.recommend(new SharedProductKnowledgeController.RecommendationLookup(
                    "基金", "稳健", "基金", "全部"), request);
            assertEquals(HttpStatus.OK, recommendation.getStatusCode());
            var body = recommendation.getBody();
            assertNotNull(body);
            assertEquals("COMPLETED", body.status());
            assertTrue(body.recommendations().stream().anyMatch(row -> "HTF-WJ".equals(row.code())));
            assertEquals(0, probe.storeCreations.get());
            assertEquals(0, probe.documentLoads.get());
            assertEquals(0, probe.embeddingCalls.get());
        }
    }

    private static void assertReadySubmitsIndexBuild(Map<String, Object> overrides) throws InterruptedException {
        var probe = new IndexProbe();
        try (var context = application(overrides, probe)) {
            assertTrue(context.containsBean("ragIndexBootstrapListener"));
            assertEquals(0, probe.documentLoads.get());
            publishReady(context);
            assertTrue(probe.loaded.await(5, TimeUnit.SECONDS));
            assertEquals(1, probe.documentLoads.get());
            assertEquals(1, probe.storeCreations.get());
            assertEquals(0, probe.embeddingCalls.get());
        }
    }

    private static AnnotationConfigApplicationContext application(Map<String, Object> overrides, IndexProbe probe) {
        var context = new AnnotationConfigApplicationContext();
        var properties = new HashMap<String, Object>(overrides);
        properties.put("models.rag-rerank.url", "https://unused.xf-yun.com/rerank");
        properties.put("models.rag-rerank.model", "unused");
        properties.put("models.rag-rerank.api-key", java.util.UUID.randomUUID().toString());
        properties.put("bank.shared-rag.enabled", "true");
        properties.put("bank.shared-rag.token", LOOPBACK_TEST_BINDING);
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("component-test", properties));
        context.register(RagRetrievalConfiguration.class, SharedProductKnowledgeController.class);
        context.registerBean(SharedProductCatalogReader.class, () -> new SharedProductCatalogReader());
        context.registerBean(MockBankingService.class, MockBankingService::new);
        context.registerBean("countedDocumentSource", RagDocumentSource.class, () -> probe,
                definition -> definition.setPrimary(true));
        context.registerBean("ragEmbeddingModel", EmbeddingModel.class,
                () -> forbiddenCalls(EmbeddingModel.class, probe.embeddingCalls));
        context.registerBean("ragVectorStore", VectorStore.class, () -> {
            probe.storeCreations.incrementAndGet();
            return forbiddenCalls(VectorStore.class, new AtomicInteger());
        }, definition -> definition.setScope(ConfigurableBeanFactory.SCOPE_PROTOTYPE));
        context.registerBean("businessRagRetriever", DocumentRetriever.class,
                () -> (query, topK) -> { throw new AssertionError("recommendation must not retrieve knowledge"); });
        context.registerBean("businessRagReRanker", ReRanker.class,
                () -> (query, candidates, topK) -> { throw new AssertionError("recommendation must not rerank knowledge"); });
        context.registerBean(RagOutcomeRecorder.class,
                () -> (outcome, time, candidateCount, topK) -> { throw new AssertionError("unexpected retrieval outcome"); });
        context.refresh();
        return context;
    }

    private static void publishReady(AnnotationConfigApplicationContext context) {
        context.publishEvent(new ApplicationReadyEvent(new SpringApplication(RagRetrievalConfiguration.class),
                new String[0], context, Duration.ZERO));
    }

    private static <T> T forbiddenCalls(Class<T> type, AtomicInteger calls) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            calls.incrementAndGet();
            throw new AssertionError("unexpected call to " + method.getName());
        }));
    }

    private static final class IndexProbe implements RagDocumentSource {
        private final AtomicInteger documentLoads = new AtomicInteger();
        private final AtomicInteger storeCreations = new AtomicInteger();
        private final AtomicInteger embeddingCalls = new AtomicInteger();
        private final CountDownLatch loaded = new CountDownLatch(1);

        @Override public String knowledgeVersion() { return "startup-component-probe"; }
        @Override public String sourceType() { return "startup-component-probe"; }

        @Override public List<RagDocument> loadAll() {
            documentLoads.incrementAndGet();
            loaded.countDown();
            return List.of();
        }
    }
}
