package com.mobileagent.app.observability.rag;

import com.mobileagent.app.observability.MetricsRegistry;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class RagMetricsGovernedCatalogTest {

    private final MetricsRegistry metricsRegistry = mock(MetricsRegistry.class);
    private final RagMetrics ragMetrics = new RagMetrics(metricsRegistry);

    @Test
    void retrievalLatencyAlsoUsesGovernedRun006Identity() {
        ragMetrics.recordRetrieval(
                42L,
                3,
                1.0,
                RagConstants.TAG_COLLECTION, "reference-corpus",
                RagConstants.TAG_RETRIEVER, "minimal-reference");

        verify(metricsRegistry).recordCatalogDuration(
                "RUN-006", 42L, "vector_store", "reference-corpus");
    }

    @Test
    void rerankLatencyAlsoUsesGovernedRun007Identity() {
        ragMetrics.recordRerank(
                17L,
                0.8,
                RagConstants.TAG_COLLECTION, "reference-corpus",
                RagConstants.TAG_RERANKER, "minimal-reranker");

        verify(metricsRegistry).recordCatalogDuration(
                "RUN-007", 17L, "rerank_model", "minimal-reranker");
    }
}
