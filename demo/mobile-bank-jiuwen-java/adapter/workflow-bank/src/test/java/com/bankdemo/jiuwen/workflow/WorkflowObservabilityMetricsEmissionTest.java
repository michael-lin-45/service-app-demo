package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.NativeMeterSource;
import com.bankdemo.jiuwen.result.meter.TtftMeterFixture;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputTurnBoundaryFactory;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.SessionEventOutbox;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.SessionEventTransport;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkflowObservabilityMetricsEmissionTest {

    private static final AttributeKey<String> AI_METRIC_ID = AttributeKey.stringKey("ai.metric.id");
    private static final AttributeKey<String> AI_METRIC_KIND = AttributeKey.stringKey("ai.metric.kind");
    private static final AttributeKey<String> ENDPOINT = AttributeKey.stringKey("endpoint");
    private static final AttributeKey<String> MODALITY = AttributeKey.stringKey("modality");
    private static final AttributeKey<String> CHANNEL = AttributeKey.stringKey("channel");
    private static final AttributeKey<String> HANDOFF_REASON = AttributeKey.stringKey("handoff_reason");
    private static final AttributeKey<String> MODEL = AttributeKey.stringKey("model");
    private static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error_type");
    private static final AttributeKey<String> TOP_K = AttributeKey.stringKey("top_k");
    private static final AttributeKey<String> CANDIDATE_COUNT = AttributeKey.stringKey("candidate_count");
    private static final AttributeKey<String> COLLECTION = AttributeKey.stringKey("collection");
    private static final AttributeKey<String> RETRIEVER = AttributeKey.stringKey("retriever");

    @TempDir
    Path temp;

    @Test
    void turnLifecycleEmitsRel016Agt001Usg003Run017PeakAndBus001() throws Exception {
        InMemoryMetricReader reader = InMemoryMetricReader.create();
        SdkMeterProvider provider = SdkMeterProvider.builder().registerMetricReader(reader).build();
        AtomicLong clock = new AtomicLong(1_000_000L);
        NativeMeterSource meterSource = new NativeMeterSource() {
            @Override public Meter meter() { return provider.get("workflow-test"); }
            @Override public boolean recordingEnabled() { return true; }
            @Override public boolean exporting() { return true; }
            @Override public void close() { provider.close(); }
        };

        SessionEventTransport transport = (id, producer, body) ->
                new SessionEventTransport.DeliveryReceipt(SessionEventTransport.Disposition.ACCEPTED, id, null);
        try (var outbox = new SessionEventOutbox(
                temp.resolve("turn-metrics.db"),
                WorkflowServerTurnMetricsOwner.PRODUCER,
                transport,
                Clock.systemUTC(),
                Duration.ZERO,
                Duration.ZERO);
             var owner = WorkflowServerTurnMetricsOwner.create(true, () -> meterSource, clock::get)) {
            var factory = InputTurnBoundaryFactory.ownedInputV1(
                    WorkflowServerTurnMetricsOwner.SYSTEM,
                    WorkflowServerTurnMetricsOwner.PRODUCER,
                    outbox,
                    Clock.systemUTC());

            // Idle startup must not emit RUN-017 or counters before any admitted turn.
            assertTrue(reader.collectAllMetrics().isEmpty(), "No metrics should emit before first admitted turn");

            // Non-handoff turn 1 + duplicate admit check on same boundary
            ServeRequest req1 = serveRequest("请帮我分析稳健收益产品");
            var boundary1 = factory.openOwned(req1);
            req1.setInputTurnContext(boundary1);
            var turn1 = owner.businessStarted().admit(factory, req1, boundary1);
            var turn1Dup = owner.businessStarted().admit(factory, req1, boundary1);
            assertSame(turn1, turn1Dup);

            // Concurrent non-handoff turn 2 overlaps turn 1 -> concurrency peak reaches 2
            ServeRequest req2 = serveRequest("查活期存款余额");
            var boundary2 = factory.openOwned(req2);
            req2.setInputTurnContext(boundary2);
            var turn2 = owner.businessStarted().admit(factory, req2, boundary2);

            clock.addAndGet(25_000_000L);
            turn1.terminal(WorkflowServerTurnMetricsOwner.Terminal.COMPLETED);
            // Duplicate terminal call must not decrement concurrency below real active count
            turn1.terminal(WorkflowServerTurnMetricsOwner.Terminal.COMPLETED);

            // Turn 3 with handoff keyword overlaps turn 2 -> peak remains 2
            ServeRequest req3 = serveRequest("转人工客服处理");
            var boundary3 = factory.openOwned(req3);
            req3.setInputTurnContext(boundary3);
            var turn3 = owner.businessStarted().admit(factory, req3, boundary3);

            // Scrape while turn2 and turn3 are active -> RUN-017 peak = 2
            Collection<MetricData> firstScrape = reader.collectAllMetrics();
            LongPointData concurrencyPeak = singleLongPoint(firstScrape, "ai.agent.run.concurrency", "1");
            assertEquals(2L, concurrencyPeak.getValue());
            assertEquals(Attributes.of(AI_METRIC_ID, "RUN-017", AI_METRIC_KIND, "gauge"), concurrencyPeak.getAttributes());

            // End both remaining turns -> second scrape reports peak 2 held during interval and resets peak to current 0;
            // third scrape with no new turns reports 0 (PeakHolding semantics).
            clock.addAndGet(40_000_000L);
            turn2.terminal(WorkflowServerTurnMetricsOwner.Terminal.COMPLETED);
            turn3.terminal(WorkflowServerTurnMetricsOwner.Terminal.COMPLETED);

            Collection<MetricData> secondScrape = reader.collectAllMetrics();
            LongPointData intervalPeak = singleLongPoint(secondScrape, "ai.agent.run.concurrency", "1");
            assertEquals(2L, intervalPeak.getValue());

            Collection<MetricData> thirdScrape = reader.collectAllMetrics();
            LongPointData concurrencyAfterReset = singleLongPoint(thirdScrape, "ai.agent.run.concurrency", "1");
            assertEquals(0L, concurrencyAfterReset.getValue());

            // Verify REL-016
            LongPointData rel016 = singleLongPoint(secondScrape, "ai.agent.http.request.count", "1");
            assertEquals(3L, rel016.getValue());
            assertEquals(Attributes.of(
                    AI_METRIC_ID, "REL-016",
                    AI_METRIC_KIND, "counter",
                    ENDPOINT, WorkflowServerTurnMetricsOwner.ENDPOINT),
                    rel016.getAttributes());

            // Verify AGT-001 (strictly without phase/status/entrypoint/workflow_id)
            LongPointData agt001 = singleLongPoint(secondScrape, "ai.agent.run.count", "1");
            assertEquals(3L, agt001.getValue());
            assertEquals(Attributes.of(AI_METRIC_ID, "AGT-001", AI_METRIC_KIND, "counter"), agt001.getAttributes());

            // Verify USG-003
            LongPointData usg003 = singleLongPoint(secondScrape, "ai.agent.question.total.count", "1");
            assertEquals(3L, usg003.getValue());
            assertEquals(Attributes.of(
                    AI_METRIC_ID, "USG-003",
                    AI_METRIC_KIND, "counter",
                    MODALITY, "text",
                    CHANNEL, "app"),
                    usg003.getAttributes());

            // Verify BUS-001 (only req3 matched HandoffKeyword)
            LongPointData bus001 = singleLongPoint(secondScrape, "ai.agent.handoff.user.initiated.count", "1");
            assertEquals(1L, bus001.getValue());
            assertEquals(Attributes.of(
                    AI_METRIC_ID, "BUS-001",
                    AI_METRIC_KIND, "counter",
                    HANDOFF_REASON, "keyword",
                    CHANNEL, "app"),
                    bus001.getAttributes());

            // Invalid boundary must be NOOP and change nothing
            ServeRequest invalidReq = serveRequest("转人工");
            var foreignFactory = InputTurnBoundaryFactory.ownedInputV1("other-system", "other-producer", outbox, Clock.systemUTC());
            var foreignBoundary = foreignFactory.openOwned(invalidReq);
            invalidReq.setInputTurnContext(foreignBoundary);
            owner.businessStarted().admit(foreignFactory, invalidReq, foreignBoundary)
                    .terminal(WorkflowServerTurnMetricsOwner.Terminal.COMPLETED);
            Collection<MetricData> afterInvalid = reader.collectAllMetrics();
            assertEquals(3L, singleLongPoint(afterInvalid, "ai.agent.http.request.count", "1").getValue());
            assertEquals(1L, singleLongPoint(afterInvalid, "ai.agent.handoff.user.initiated.count", "1").getValue());

            ServeRequest englishReq = serveRequest("Please connect me to a live agent");
            var englishBoundary = factory.openOwned(englishReq);
            englishReq.setInputTurnContext(englishBoundary);
            var englishTurn = owner.businessStarted().admit(factory, englishReq, englishBoundary);
            assertSame(englishTurn, owner.businessStarted().admit(factory, englishReq, englishBoundary));
            englishTurn.terminal(WorkflowServerTurnMetricsOwner.Terminal.COMPLETED);
            Collection<MetricData> afterEnglish = reader.collectAllMetrics();
            assertEquals(4L, singleLongPoint(afterEnglish, "ai.agent.http.request.count", "1").getValue());
            LongPointData englishHandoff = singleLongPoint(afterEnglish, "ai.agent.handoff.user.initiated.count", "1");
            assertEquals(2L, englishHandoff.getValue());
            assertEquals(bus001.getAttributes(), englishHandoff.getAttributes());

            record ServiceMention(String text, long increment) {}
            var serviceMentions = List.of(
                    new ServiceMention("I do not want a human agent. Show my balance.", 0),
                    new ServiceMention("What are your customer service hours?", 0),
                    new ServiceMention("Can I talk to human support?", 1),
                    new ServiceMention("不要转人工，先查余额", 0),
                    new ServiceMention("取消转人工", 0),
                    new ServiceMention("人工客服几点上班？", 0),
                    new ServiceMention("请转人工处理", 1));
            long handoffCount = 2;
            for (var mention : serviceMentions) {
                var req = serveRequest(mention.text());
                var boundary = factory.openOwned(req);
                req.setInputTurnContext(boundary);
                var turn = owner.businessStarted().admit(factory, req, boundary);
                assertSame(turn, owner.businessStarted().admit(factory, req, boundary));
                turn.terminal(WorkflowServerTurnMetricsOwner.Terminal.COMPLETED);
                handoffCount += mention.increment();
                assertEquals(handoffCount, singleLongPoint(reader.collectAllMetrics(),
                        "ai.agent.handoff.user.initiated.count", "1").getValue(), mention.text());
            }
            Collection<MetricData> afterServiceMentions = reader.collectAllMetrics();
            assertEquals(11L, singleLongPoint(afterServiceMentions, "ai.agent.http.request.count", "1").getValue());
            assertEquals(4L, singleLongPoint(afterServiceMentions, "ai.agent.handoff.user.initiated.count", "1").getValue());
        }
        assertSame(WorkflowLifecycleMeters.NOOP, WorkflowLifecycleMeters.activeOrNoop());
    }

    @Test
    void llmLifecycleEmitsRel018StartedAndFailedForErrorEmptyAndBlankResponses() throws Exception {
        InMemoryMetricReader reader = InMemoryMetricReader.create();
        SdkMeterProvider provider = SdkMeterProvider.builder().registerMetricReader(reader).build();
        AtomicInteger mode = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int step = mode.get();
            int status;
            String body;
            switch (step) {
                case 0 -> {
                    status = 200;
                    body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"正常答复\"}}]}";
                }
                case 1 -> {
                    status = 500;
                    body = "{\"error\":{\"message\":\"upstream failure\",\"type\":\"server_error\"}}";
                }
                case 2 -> {
                    status = 200;
                    body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\"}}]}";
                }
                case 3 -> {
                    status = 200;
                    body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"   \"}}]}";
                }
                default -> {
                    status = 200;
                    body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\","
                            + "\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\","
                            + "\"function\":{\"name\":\"run_balance_workflow\",\"arguments\":\"{}\"}}]}}]}";
                }
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();

        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        try (WorkflowLifecycleMeters meters = WorkflowLifecycleMeters.create(provider.get("llm-test"), () -> true);
             WorkflowGenAiOwner genAiOwner = new WorkflowGenAiOwner(TtftMeterFixture.create(), false, () -> meters)) {

            Model observed = WorkflowModelFactory.routing(
                    new MockEnvironment(),
                    "routing",
                    baseUrl,
                    "unused-fixture-key",
                    "qwen-plus",
                    genAiOwner::observe).get();

            // 1. Success call via real OpenAIModelClient + ProviderHttpExchange + NativeModelMeterObservation
            mode.set(0);
            WorkflowModelObservation.request(Span.getInvalid(), observed, List.of(new UserMessage("hi")), () -> meters);
            AssistantMessage r0 = observed.invoke(List.of(new UserMessage("hi"))).toCompletableFuture().join();
            WorkflowModelObservation.response(Span.getInvalid(), r0, () -> meters);

            // 2. HTTP 500 provider error
            mode.set(1);
            try {
                observed.invoke(List.of(new UserMessage("fail"))).toCompletableFuture().join();
            } catch (RuntimeException expected) {
            }

            // 3. Empty string response
            mode.set(2);
            WorkflowModelObservation.request(Span.getInvalid(), observed, List.of(new UserMessage("empty")), () -> meters);
            AssistantMessage r2 = observed.invoke(List.of(new UserMessage("empty"))).toCompletableFuture().join();
            WorkflowModelObservation.response(Span.getInvalid(), r2, () -> meters);

            // 4. Whitespace-only response caught via WorkflowModelObservation without double-counting start
            mode.set(3);
            WorkflowModelObservation.request(Span.getInvalid(), observed, List.of(new UserMessage("blank")), () -> meters);
            AssistantMessage r3 = observed.invoke(List.of(new UserMessage("blank"))).toCompletableFuture().join();
            WorkflowModelObservation.response(Span.getInvalid(), r3, () -> meters);

            // 5. Tool-call response with empty text is NOT an empty failure
            mode.set(4);
            WorkflowModelObservation.request(Span.getInvalid(), observed, List.of(new UserMessage("tool")), () -> meters);
            AssistantMessage r4 = observed.invoke(List.of(new UserMessage("tool"))).toCompletableFuture().join();
            WorkflowModelObservation.response(Span.getInvalid(), r4, () -> meters);

            // 6. Unwrapped direct WorkflowModelObservation call returning null response
            Model rawModel = WorkflowModelFactory.routing(
                    new MockEnvironment(),
                    "routing",
                    baseUrl,
                    "unused-fixture-key",
                    "qwen-plus",
                    m -> m).get();
            WorkflowModelObservation.request(Span.getInvalid(), rawModel, List.of(new UserMessage("direct-null")), () -> meters);
            WorkflowModelObservation.response(Span.getInvalid(), null, () -> meters);

            Collection<MetricData> metrics = reader.collectAllMetrics();

            LongPointData started = singleLongPoint(metrics, "llm.call.started", "1");
            assertEquals(6L, started.getValue());
            assertEquals(Attributes.of(MODEL, "qwen-plus"), started.getAttributes());
            assertNull(started.getAttributes().get(AI_METRIC_ID));
            assertNull(started.getAttributes().get(AI_METRIC_KIND));

            MetricData failedMetric = findMetric(metrics, "llm.call.failed");
            assertEquals("1", failedMetric.getUnit());
            List<LongPointData> failedPoints = failedMetric.getLongSumData().getPoints().stream().toList();
            long nonEmptyErrorCount = failedPoints.stream()
                    .filter(p -> "qwen-plus".equals(p.getAttributes().get(MODEL))
                            && !"empty_response".equals(p.getAttributes().get(ERROR_TYPE))
                            && p.getAttributes().get(ERROR_TYPE) != null
                            && !p.getAttributes().get(ERROR_TYPE).isBlank())
                    .mapToLong(LongPointData::getValue).sum();
            long emptyOutcomeCount = failedPoints.stream()
                    .filter(p -> "qwen-plus".equals(p.getAttributes().get(MODEL))
                            && "empty_response".equals(p.getAttributes().get(ERROR_TYPE)))
                    .mapToLong(LongPointData::getValue).sum();
            assertEquals(1L, nonEmptyErrorCount);
            assertEquals(3L, emptyOutcomeCount);
            failedPoints.forEach(p -> {
                assertNull(p.getAttributes().get(AI_METRIC_ID));
                assertNull(p.getAttributes().get(AI_METRIC_KIND));
            });
        } finally {
            server.stop(0);
            provider.close();
        }
    }

    @Test
    void sharedRagClientEmitsRun008DurationAndBinaryQlt011HitRate() throws Exception {
        InMemoryMetricReader reader = InMemoryMetricReader.create();
        SdkMeterProvider provider = SdkMeterProvider.builder().registerMetricReader(reader).build();
        AtomicInteger scenario = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/bank/product-knowledge", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int step = scenario.getAndIncrement();
            int status;
            String body;
            if (step == 0) {
                status = 200;
                body = """
                        {"productName":"稳利宝稳健版","retrievalOutcome":"HIT","businessOutcome":"HIT",
                        "knowledgeVersion":"kb-v7","evidenceSource":"RAG_KNOWLEDGE_BASE",
                        "references":[{"documentId":"doc-1","productCode":"WLB-WJ","sourceVersion":"src-v1"}],
                        "evidenceText":"该产品支持T+0赎回"}
                        """;
            } else if (step == 1) {
                status = 200;
                body = """
                        {"productName":"稳利宝稳健版","retrievalOutcome":"EMPTY","businessOutcome":"EMPTY",
                        "knowledgeVersion":"kb-v7","evidenceSource":"NONE",
                        "references":[],"evidenceText":""}
                        """;
            } else if (step == 2) {
                status = 200;
                body = """
                        {"productName":"稳利宝稳健版","retrievalOutcome":"EMPTY","businessOutcome":"FALLBACK_HIT",
                        "knowledgeVersion":"catalog-v2","evidenceSource":"PRODUCT_CATALOG",
                        "references":[{"documentId":"cat-1","productCode":"WLB-WJ","sourceVersion":"catalog-v2"}],
                        "evidenceText":"目录兜底说明"}
                        """;
            } else {
                status = 500;
                body = "error";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();

        try (WorkflowLifecycleMeters meters = WorkflowLifecycleMeters.create(provider.get("rag-test"), () -> true)) {
            AtomicLong fakeClock = new AtomicLong(0L);
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/internal/bank/product-knowledge";
            SharedProductKnowledgeClient client = SharedProductKnowledgeClient.configured(
                    endpoint,
                    "test-token-0123456789abcdef",
                    OpenTelemetry.noop().getTracer("rag-test"),
                    () -> meters,
                    () -> fakeClock.addAndGet(12_500_000L)); // 12.5 ms between start and end per call

            var hit = client.lookup("稳利宝稳健版", "能随时赎回吗");
            assertNotNull(hit);
            assertEquals("HIT", hit.retrievalOutcome(), () -> "err=" + hit.retrievalErrorType());

            var empty = client.lookup("稳利宝稳健版", "未知条款");
            assertNotNull(empty);
            assertEquals("EMPTY", empty.retrievalOutcome());

            var fallback = client.lookup("稳利宝稳健版", "起购金额");
            assertNotNull(fallback);
            assertEquals("FALLBACK_HIT", fallback.businessOutcome());
            assertEquals("EMPTY", fallback.retrievalOutcome());

            var error = client.lookup("稳利宝稳健版", "服务异常");
            assertNotNull(error);
            assertEquals("ERROR", error.retrievalOutcome());

            // Blank product name returns null without calling RAG -> emits nothing
            assertNull(client.lookup("   ", "ignored"));

            Collection<MetricData> metrics = reader.collectAllMetrics();

            MetricData run008 = findMetric(metrics, "ai.agent.rag.retrieval.total.duration");
            assertEquals("ms", run008.getUnit());
            List<HistogramPointData> durationPoints = run008.getHistogramData().getPoints().stream().toList();
            assertEquals(4L, durationPoints.stream().mapToLong(HistogramPointData::getCount).sum());
            assertEquals(50.0d, durationPoints.stream().mapToDouble(HistogramPointData::getSum).sum(), 0.01d);

            HistogramPointData hitDuration = durationPoints.stream()
                    .filter(p -> "1".equals(p.getAttributes().get(CANDIDATE_COUNT)))
                    .findFirst().orElseThrow();
            assertEquals(Attributes.of(
                    AI_METRIC_ID, "RUN-008",
                    AI_METRIC_KIND, "timer",
                    TOP_K, "1",
                    CANDIDATE_COUNT, "1"),
                    hitDuration.getAttributes());
            assertEquals(25.0d, hitDuration.getSum(), 0.01d); // 1 HIT (count=1) + 1 FALLBACK_HIT (count=1) = 2 * 12.5 ms

            MetricData hitRate = findMetric(metrics, "deepflux.rag.retrieval.hit_rate");
            assertEquals("1", hitRate.getUnit());
            List<HistogramPointData> hitRatePoints = hitRate.getHistogramData().getPoints().stream().toList();
            assertEquals(1, hitRatePoints.size());
            HistogramPointData point = hitRatePoints.get(0);
            assertEquals(4L, point.getCount());
            assertEquals(1.0d, point.getSum(), 1e-6); // 1 HIT out of 4 attempts = 0.25 hit rate (0.75 miss rate for QLT-011)
            assertEquals(Attributes.of(
                    COLLECTION, WorkflowLifecycleMeters.SHARED_RAG_COLLECTION,
                    RETRIEVER, WorkflowLifecycleMeters.SHARED_RAG_RETRIEVER),
                    point.getAttributes());
            assertNull(point.getAttributes().get(AI_METRIC_ID));
            assertNull(point.getAttributes().get(AI_METRIC_KIND));
        } finally {
            server.stop(0);
            provider.close();
        }
    }

    private static ServeRequest serveRequest(String userMessage) {
        ServeRequest request = new ServeRequest();
        request.setConversationId("conv-" + UUID.randomUUID());
        request.setObservationContext(Context.root());
        request.setMessages(List.of(Map.of("role", "user", "content", userMessage)));
        return request;
    }

    private static MetricData findMetric(Collection<MetricData> metrics, String name) {
        return metrics.stream()
                .filter(m -> name.equals(m.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing metric " + name + " in " + metrics.stream().map(MetricData::getName).toList()));
    }

    private static LongPointData singleLongPoint(Collection<MetricData> metrics, String name, String expectedUnit) {
        MetricData metric = findMetric(metrics, name);
        assertEquals(expectedUnit, metric.getUnit(), "Unexpected unit for " + name);
        Collection<LongPointData> points = switch (metric.getType()) {
            case LONG_SUM -> metric.getLongSumData().getPoints();
            case LONG_GAUGE -> metric.getLongGaugeData().getPoints();
            default -> throw new AssertionError("Unexpected metric type " + metric.getType() + " for " + name);
        };
        assertFalse(points.isEmpty(), "Expected at least 1 point for " + name);
        assertEquals(1, points.size(), "Expected single point for " + name + " but got " + points);
        return points.iterator().next();
    }
}
