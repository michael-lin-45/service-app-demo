package com.bankdemo.jiuwen.workflow;

import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class SharedProductKnowledgeStageMetricsTest {
    private static final String VERSION_HEADER = "X-Bank-Rag-Stage-Timings";
    private static final String RETRIEVE_HEADER = "X-Bank-Rag-Retrieve";
    private static final String RERANK_HEADER = "X-Bank-Rag-Rerank";
    // Same v1 response format produced and verified at the shared RAG controller.
    private static final String RETRIEVE = "125500000;simple;demo-product-catalog-v1;8";
    private static final String RERANK = "425000;local-product-metadata-v1;3;8";
    private static final String PRODUCT = "稳利宝稳健版";
    private static final String EMPTY = """
            {"productName":"稳利宝稳健版","retrievalOutcome":"EMPTY","businessOutcome":"EMPTY",
             "knowledgeVersion":"kb-v1","evidenceSource":"NONE","references":[],"evidenceText":""}
            """;
    private static final String HIT = """
            {"productName":"稳利宝稳健版","retrievalOutcome":"HIT","businessOutcome":"HIT",
             "knowledgeVersion":"kb-v1","evidenceSource":"RAG_KNOWLEDGE_BASE",
             "references":[{"documentId":"doc-1","productCode":"WLB-WJ","sourceVersion":"v1"}],
             "evidenceText":"test evidence"}
            """;
    private static final Map<String, List<String>> BOTH_STAGES = Map.of(
            VERSION_HEADER, List.of("v1"), RETRIEVE_HEADER, List.of(RETRIEVE), RERANK_HEADER, List.of(RERANK));

    @Test
    void negotiatedTrustedResponseRecordsEachStageOnlyOnceInJiuwenResourceWithCatalogLabels() throws Exception {
        try (var fixture = new Fixture(200, HIT, BOTH_STAGES, true)) {
            var result = fixture.lookup();
            assertEquals("v1", fixture.requestedVersion.get());
            assertEquals("HIT", result.businessOutcome());
            assertEquals("doc-1", result.references().get(0).documentId());

            assertPoint(fixture.metric(WorkflowLifecycleMeters.RUN_006_METRIC), 125.5,
                    "ai.metric.id", "RUN-006", "ai.metric.kind", "timer",
                    "vector_store", "simple", "index", "demo-product-catalog-v1", "top_k", "8", "query_type", "text");
            assertPoint(fixture.metric(WorkflowLifecycleMeters.RUN_007_METRIC), 0.425,
                    "ai.metric.id", "RUN-007", "ai.metric.kind", "timer",
                    "rerank_model", "local-product-metadata-v1", "top_k", "3", "candidate_count", "8");
            assertPoint(fixture.metric(WorkflowLifecycleMeters.RUN_008_METRIC), 902,
                    "ai.metric.id", "RUN-008", "ai.metric.kind", "timer", "top_k", "3", "candidate_count", "8");
            assertEquals(1d, onlyPoint(fixture.metric(WorkflowLifecycleMeters.RAG_HIT_RATE_METRIC)).getSum());
        }
    }

    @Test
    void validEmptyKnowledgeMayStillCarryOnlyTheStageThatOccurred() throws Exception {
        var headers = Map.of(VERSION_HEADER, List.of("v1"), RETRIEVE_HEADER, List.of(RETRIEVE));
        try (var fixture = new Fixture(200, EMPTY, headers, true)) {
            assertEquals("EMPTY", fixture.lookup().retrievalOutcome());
            assertEquals(1, onlyPoint(fixture.metric(WorkflowLifecycleMeters.RUN_006_METRIC)).getCount());
            assertFalse(fixture.hasMetric(WorkflowLifecycleMeters.RUN_007_METRIC));
            assertPoint(fixture.metric(WorkflowLifecycleMeters.RUN_008_METRIC), 902,
                    "ai.metric.id", "RUN-008", "ai.metric.kind", "timer", "top_k", "8");
            assertEquals(0d, onlyPoint(fixture.metric(WorkflowLifecycleMeters.RAG_HIT_RATE_METRIC)).getSum());
        }
    }

    @Test
    void legacyAndUnknownVersionResponsesKeepBaseKnowledgeWithoutStagePoints() throws Exception {
        for (var headers : List.of(Map.<String, List<String>>of(), Map.of(
                VERSION_HEADER, List.of("v2"), RETRIEVE_HEADER, List.of(RETRIEVE), RERANK_HEADER, List.of(RERANK)))) {
            try (var fixture = new Fixture(200, HIT, headers, true)) {
                assertEquals("HIT", fixture.lookup().businessOutcome());
                assertEquals("v1", fixture.requestedVersion.get());
                assertNoStagePoints(fixture);
                assertEquals(1, onlyPoint(fixture.metric(WorkflowLifecycleMeters.RUN_008_METRIC)).getCount());
                assertPoint(fixture.metric(WorkflowLifecycleMeters.RUN_008_METRIC), 902,
                        "ai.metric.id", "RUN-008", "ai.metric.kind", "timer");
            }
        }
    }

    @Test
    void malformedOrDuplicateHeadersCannotGenerateStageMetrics() throws Exception {
        var headers = Map.of(
                VERSION_HEADER, List.of("v1"), RETRIEVE_HEADER, List.of(RETRIEVE, RETRIEVE),
                RERANK_HEADER, List.of("99999999999;local-product-metadata-v1;3;8"));
        try (var fixture = new Fixture(200, HIT, headers, true)) {
            assertEquals("HIT", fixture.lookup().businessOutcome());
            assertNoStagePoints(fixture);
        }
    }

    @Test
    void transportOrInvalidBusinessEvidenceCannotGenerateStageMetrics() throws Exception {
        try (var rejected = new Fixture(503, EMPTY, BOTH_STAGES, true);
             var mismatched = new Fixture(200, HIT.replace("WLB-WJ", "other-code"), BOTH_STAGES, true)) {
            assertEquals("HTTP_STATUS_503", rejected.lookup().retrievalErrorType());
            assertEquals("INVALID_RESPONSE", mismatched.lookup().retrievalErrorType());
            assertNoStagePoints(rejected);
            assertNoStagePoints(mismatched);
        }
    }

    @Test
    void inactiveRecorderDoesNotNegotiateOwnership() throws Exception {
        try (var fixture = new Fixture(200, HIT, BOTH_STAGES, false)) {
            assertEquals("HIT", fixture.lookup().businessOutcome());
            assertNull(fixture.requestedVersion.get());
            assertNoStagePoints(fixture);
        }
    }

    @Test
    void splitsSharedLookupIntoRetrieveAndRerankStageSpansWithRealDurations() throws Exception {
        var exporter = InMemorySpanExporter.create();
        var tracerProvider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
        try (var fixture = new Fixture(200, HIT, BOTH_STAGES, true, tracerProvider.get("rag-stage-span-test"))) {
            fixture.lookup();
            assertNull(fixture.traceParent.get(), "Spring must start its own trace");
            assertEquals("v1", fixture.requestedVersion.get());
            var spans = exporter.getFinishedSpanItems();
            var retrieve = spans.stream().filter(s -> s.getName().equals("RAG:retrieve")).findFirst().orElseThrow();
            var rerank = spans.stream().filter(s -> s.getName().equals("RAG:rerank")).findFirst().orElseThrow();
            var parent = spans.stream().filter(s -> s.getName().equals("http.client.shared_product_knowledge"))
                    .findFirst().orElseThrow();
            assertEquals(125_500_000L, retrieve.getEndEpochNanos() - retrieve.getStartEpochNanos());
            assertEquals(425_000L, rerank.getEndEpochNanos() - rerank.getStartEpochNanos());
            assertEquals(parent.getSpanId(), retrieve.getParentSpanId());
            assertEquals(parent.getSpanId(), rerank.getParentSpanId());
            assertNull(parent.getAttributes().get(AttributeKey.stringKey("ai.span.kind")));
            assertNull(parent.getAttributes().get(AttributeKey.stringKey("rag.retriever")));
            assertEquals(io.opentelemetry.api.trace.StatusCode.OK, retrieve.getStatus().getStatusCode());
            assertEquals(io.opentelemetry.api.trace.StatusCode.OK, rerank.getStatus().getStatusCode());
            assertEquals("simple", retrieve.getAttributes().get(AttributeKey.stringKey("rag.retriever")));
            assertEquals("8", retrieve.getAttributes().get(AttributeKey.stringKey("rag.top_k")));
            assertEquals("3", rerank.getAttributes().get(AttributeKey.stringKey("rag.top_k")));
            assertEquals("8", rerank.getAttributes().get(AttributeKey.stringKey("rag.candidate_count")));
        } finally {
            tracerProvider.close();
            exporter.close();
        }
    }

    @Test
    void keepsCompositeRagSpanWhenStageHeadersAreUnavailable() throws Exception {
        var exporter = InMemorySpanExporter.create();
        var tracerProvider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
        try (var fixture = new Fixture(503, EMPTY, Map.of(), true, tracerProvider.get("rag-stage-span-test"))) {
            fixture.lookup();
            var spans = exporter.getFinishedSpanItems();
            var parent = spans.stream().filter(s -> s.getName().equals("RAG:shared_product_knowledge"))
                    .findFirst().orElseThrow();
            assertEquals("RAG", parent.getAttributes().get(AttributeKey.stringKey("ai.span.kind")));
            assertFalse(spans.stream().anyMatch(s -> s.getName().startsWith("RAG:retrieve") || s.getName().startsWith("RAG:rerank")));
        } finally {
            tracerProvider.close();
            exporter.close();
        }
    }

    private static void assertNoStagePoints(Fixture fixture) {
        assertFalse(fixture.hasMetric(WorkflowLifecycleMeters.RUN_006_METRIC));
        assertFalse(fixture.hasMetric(WorkflowLifecycleMeters.RUN_007_METRIC));
    }

    private static void assertPoint(MetricData metric, double sum, String... tags) {
        assertEquals("ms", metric.getUnit());
        assertEquals(WorkflowBankApplication.SYSTEM_KEY,
                metric.getResource().getAttribute(AttributeKey.stringKey("system_key")));
        assertEquals(WorkflowBankApplication.PRODUCER,
                metric.getResource().getAttribute(AttributeKey.stringKey("producer.id")));
        var point = onlyPoint(metric);
        assertEquals(1, point.getCount());
        assertEquals(sum, point.getSum(), 1e-8);
        var expected = Attributes.builder();
        for (int i = 0; i < tags.length; i += 2) {
            expected.put(tags[i], tags[i + 1]);
        }
        assertEquals(expected.build(), point.getAttributes());
    }

    private static HistogramPointData onlyPoint(MetricData metric) {
        var points = metric.getHistogramData().getPoints();
        assertEquals(1, points.size());
        return points.iterator().next();
    }

    private static final class Fixture implements AutoCloseable {
        private final AtomicReference<String> requestedVersion = new AtomicReference<>();
        private final AtomicReference<String> traceParent = new AtomicReference<>();
        private final InMemoryMetricReader reader = InMemoryMetricReader.create();
        private final SdkMeterProvider provider = SdkMeterProvider.builder().registerMetricReader(reader)
                .setResource(Resource.create(Attributes.builder()
                        .put("system_key", WorkflowBankApplication.SYSTEM_KEY)
                        .put("producer.id", WorkflowBankApplication.PRODUCER)
                        .build()))
                .build();
        private final HttpServer server;
        private final WorkflowLifecycleMeters meters;
        private final io.opentelemetry.api.trace.Tracer tracer;

        private Fixture(int status, String body, Map<String, List<String>> headers, boolean enabled) throws Exception {
            this(status, body, headers, enabled, OpenTelemetry.noop().getTracer("rag-stage-test"));
        }

        private Fixture(int status, String body, Map<String, List<String>> headers, boolean enabled,
                        io.opentelemetry.api.trace.Tracer tracer) throws Exception {
            this.tracer = tracer;
            meters = WorkflowLifecycleMeters.create(provider.get("rag-stage-test"), () -> enabled);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/internal/bank/product-knowledge", exchange -> {
                try (exchange) {
                    exchange.getRequestBody().readAllBytes();
                    requestedVersion.set(exchange.getRequestHeaders().getFirst(VERSION_HEADER));
                    traceParent.set(exchange.getRequestHeaders().getFirst("traceparent"));
                    headers.forEach(exchange.getResponseHeaders()::put);
                    byte[] encoded = body.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(status, encoded.length);
                    exchange.getResponseBody().write(encoded);
                }
            });
            server.start();
        }

        private SharedProductKnowledgeClient.Knowledge lookup() {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/internal/bank/product-knowledge";
            var clock = new AtomicLong(1);
            var client = SharedProductKnowledgeClient.configured(endpoint, "T".repeat(32),
                    tracer, () -> meters, () -> clock.getAndAdd(902_000_000));
            return client.lookup(PRODUCT, "test question");
        }

        private boolean hasMetric(String name) {
            return reader.collectAllMetrics().stream().anyMatch(metric -> name.equals(metric.getName()));
        }

        private MetricData metric(String name) {
            return reader.collectAllMetrics().stream().filter(metric -> name.equals(metric.getName())).findFirst().orElseThrow();
        }

        @Override
        public void close() {
            server.stop(0);
            meters.close();
            provider.close();
        }
    }
}
