package com.mobileagent.app.rag;

import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.observability.metrics.MetricRecorder;
import com.mobileagent.app.observability.rag.ObsDocumentRetriever;
import com.mobileagent.app.observability.rag.ObsReRanker;
import com.mobileagent.app.observability.rag.RagMetrics;
import com.mobileagent.app.observability.rag.RagMetricsOutcomeRecorder;
import com.mobileagent.app.observability.rag.RagObservationLabels;
import com.mobileagent.app.rag.adapter.SharedProductCatalogReader;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class SharedProductRagStageTimingTest {
    private static final String VERSION_HEADER = "X-Bank-Rag-Stage-Timings";
    private static final String RETRIEVE_HEADER = "X-Bank-Rag-Retrieve";
    private static final String RERANK_HEADER = "X-Bank-Rag-Rerank";
    private static final String TOKEN = "T".repeat(32);
    private static final String INDEX = "demo-product-catalog-v1";
    private static final String RERANKER = "local-product-metadata-v1";
    private static final SharedProductKnowledgeController.Lookup INPUT =
            new SharedProductKnowledgeController.Lookup("test product", "test question");
    private static final RagDocument CANDIDATE = RagDocument.builder().id("catalog:test").score(0.1).build();

    private final MetricRecorder governed = mock(MetricRecorder.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final RagMetrics metrics = new RagMetrics(new MetricsRegistry(meters, governed));

    @Test
    void negotiatedLookupTransfersRealTimingsOnceAndRestoresLocalEmission() {
        var controller = controller((query, topK) -> List.of(CANDIDATE),
                (query, candidates, topK) -> candidates);
        var response = controller.lookup(INPUT, authorized("v1"));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("v1", response.getHeaders().getFirst(VERSION_HEADER));
        assertEquals(RagOutcome.EMPTY, response.getBody().businessOutcome());
        var retrievalNanos = observedNanos(RagConstants.METRIC_RETRIEVAL_LATENCY);
        var rerankerNanos = observedNanos(RagConstants.METRIC_RERANK_LATENCY);
        assertEquals(retrievalNanos + ";simple;" + INDEX + ";8", response.getHeaders().getFirst(RETRIEVE_HEADER));
        assertEquals(rerankerNanos + ";" + RERANKER + ";3;1", response.getHeaders().getFirst(RERANK_HEADER));
        verify(governed, never()).recordDuration(eq("RUN-006"), any(), any());
        verify(governed, never()).recordDuration(eq("RUN-007"), any(), any());
        verify(governed).recordDuration(eq("RUN-008"), any(), any());

        assertNull(meters.find("deepflux." + RagConstants.METRIC_RETRIEVAL_HIT_RATE).summary());

        var legacyResponse = controller.lookup(INPUT, authorized(null));
        var futureResponse = controller.lookup(INPUT, authorized("v2"));
        assertEquals(response.getBody(), legacyResponse.getBody());
        assertEquals(response.getBody(), futureResponse.getBody());
        assertNull(legacyResponse.getHeaders().getFirst(VERSION_HEADER));
        assertNull(futureResponse.getHeaders().getFirst(VERSION_HEADER));
        assertNull(legacyResponse.getHeaders().getFirst(RETRIEVE_HEADER));
        assertNull(futureResponse.getHeaders().getFirst(RERANK_HEADER));
        var localHitRate = meters.get("deepflux." + RagConstants.METRIC_RETRIEVAL_HIT_RATE).summary();
        assertEquals(2, localHitRate.count());
        assertEquals(0.0, localHitRate.totalAmount());
        verify(governed, times(2)).recordDuration(eq("RUN-006"), any(), argThat(tags -> tags.asMap().equals(Map.of(
                "vector_store", "simple", "index", INDEX, "top_k", "8", "query_type", "text"))));
        verify(governed, times(2)).recordDuration(eq("RUN-007"), any(), argThat(tags -> tags.asMap().equals(Map.of(
                "rerank_model", RERANKER, "top_k", "3", "candidate_count", "1"))));
    }

    @Test
    void negotiatedLookupDoesNotInventMissingStages() {
        var controller = controller((query, topK) -> { throw new IllegalStateException("fixture failure"); },
                (query, candidates, topK) -> { throw new AssertionError("rerank must be unreachable"); });
        var response = controller.lookup(INPUT, authorized("v1"));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(RagOutcome.ERROR, response.getBody().retrievalOutcome());
        assertNull(meters.find("deepflux." + RagConstants.METRIC_RETRIEVAL_HIT_RATE).summary());
        assertEquals("v1", response.getHeaders().getFirst(VERSION_HEADER));
        assertNull(response.getHeaders().getFirst(RETRIEVE_HEADER));
        assertNull(response.getHeaders().getFirst(RERANK_HEADER));
        verify(governed, never()).recordDuration(eq("RUN-006"), any(), any());
        verify(governed, never()).recordDuration(eq("RUN-007"), any(), any());
        verify(governed).recordDuration(eq("RUN-008"), any(), any());
    }

    @Test
    void realRetrievalCanTransferIndependentlyWhenRerankerFails() {
        var controller = controller((query, topK) -> List.of(CANDIDATE),
                (query, candidates, topK) -> { throw new IllegalStateException("fixture failure"); });
        var response = controller.lookup(INPUT, authorized("v1"));
        assertEquals(RagOutcome.ERROR, response.getBody().retrievalOutcome());
        assertEquals(observedNanos(RagConstants.METRIC_RETRIEVAL_LATENCY) + ";simple;" + INDEX + ";8",
                response.getHeaders().getFirst(RETRIEVE_HEADER));
        assertNull(response.getHeaders().getFirst(RERANK_HEADER));
        verify(governed, never()).recordDuration(eq("RUN-006"), any(), any());
        verify(governed, never()).recordDuration(eq("RUN-007"), any(), any());
    }

    @Test
    void unauthorizedCapabilityRequestDoesNotExecuteRetrieval() {
        var controller = controller((query, topK) -> { throw new AssertionError("retrieve must be unreachable"); },
                (query, candidates, topK) -> { throw new AssertionError("rerank must be unreachable"); });
        var request = authorized("v1");
        request.removeHeader("Authorization");
        var response = controller.lookup(INPUT, request);
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertNull(response.getHeaders().getFirst(VERSION_HEADER));
        verifyNoInteractions(governed);
    }

    @Test
    void unencodableStageStaysWithLocalRecorder() {
        var controller = controllerWithIndex((query, topK) -> List.of(CANDIDATE),
                (query, candidates, topK) -> candidates, "invalid;for;wire");
        var response = controller.lookup(INPUT, authorized("v1"));
        assertNull(response.getHeaders().getFirst(RETRIEVE_HEADER));
        assertNotNull(response.getHeaders().getFirst(RERANK_HEADER));
        verify(governed).recordDuration(eq("RUN-006"), any(Duration.class), argThat(tags -> tags.asMap().equals(Map.of(
                "vector_store", "simple", "index", "invalid;for;wire", "top_k", "8", "query_type", "text"))));
        verify(governed, never()).recordDuration(eq("RUN-007"), any(), any());
    }

    private long observedNanos(String metricName) {
        var timer = meters.get("deepflux." + metricName).timer();
        assertEquals(1, timer.count());
        return Math.round(timer.totalTime(TimeUnit.NANOSECONDS));
    }

    private SharedProductKnowledgeController controller(DocumentRetriever retriever, ReRanker reranker) {
        return controllerWithIndex(retriever, reranker, INDEX);
    }

    private SharedProductKnowledgeController controllerWithIndex(
            DocumentRetriever retriever, ReRanker reranker, String index) {
        var observedRetrieval = new ObsDocumentRetriever(retriever, metrics, "simple",
                RagObservationLabels.of(index, "simple"), null, null);
        var observedReranking = new ObsReRanker(reranker, metrics, RERANKER,
                RagObservationLabels.of(index, RERANKER), null, null);
        var pipeline = new RagPipeline(observedRetrieval, observedReranking, 0.8d, index,
                new RagMetricsOutcomeRecorder(metrics, index));
        RagKnowledgeService knowledge = (product, query) -> {
            var result = pipeline.retrieveAndRerank(query, 8, 3);
            var outcome = result.getOutcome();
            return new RagKnowledgeResult(outcome, outcome, List.of(),
                    result.getCandidateCount(), index, null, Map.of());
        };
        return new SharedProductKnowledgeController(
                knowledge, new MockBankingService(), new SharedProductCatalogReader(), TOKEN);
    }

    private static MockHttpServletRequest authorized(String version) {
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("Authorization", "Bearer " + TOKEN);
        if (version != null) {
            request.addHeader(VERSION_HEADER, version);
        }
        return request;
    }
}
