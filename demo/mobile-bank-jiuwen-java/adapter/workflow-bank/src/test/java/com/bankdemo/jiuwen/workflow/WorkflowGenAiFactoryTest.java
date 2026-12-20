package com.bankdemo.jiuwen.workflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bankdemo.jiuwen.result.meter.NativeModelMeterObservation;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.output_parsers.BaseOutputParser;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.metrics.v1.HistogramDataPoint;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

class WorkflowGenAiFactoryTest {
    @Test
    void defaultOffCreatesNoOwnerAndDoesNotRequireAnyMetricConfiguration() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(WorkflowGenAiOwner.class);
            context.refresh();
            assertTrue(context.getBeansOfType(WorkflowGenAiOwner.class).isEmpty());
        }
    }

    @Test
    void realFactoryPreservesBodyAndExportsCanonicalSecondsResourceAndOnlyTwoPointAttributes() throws Exception {
        Object global = GlobalOpenTelemetry.get();
        try (var f = new Fixture("factory-sync")) {
            assertEquals("factory body", invoke(f.models.get()).getContentAsString());
            assertEquals(1, f.providerCalls.get());
            assertTrue(f.flush());
            assertEquals(1, f.lastPoint().getCount());
            assertTrue(f.lastPoint().getSum() >= 0);
            var raw = f.lastPayload();
            var resource = raw.getResourceMetrics(0);
            Map<String, String> identity = new LinkedHashMap<>();
            resource.getResource().getAttributesList().forEach(a -> identity.put(a.getKey(), a.getValue().getStringValue()));
            assertEquals("mobile-bank-jiuwen-java", identity.get("system_key"));
            assertEquals("mobile-bank-jiuwen-java-workflow", identity.get("service.name"));
            assertEquals("workflow-fixture-1111-01", identity.get("producer.id"));
            var scope = resource.getScopeMetricsList().stream()
                    .filter(s -> s.getScope().getName().equals("openjiuwen.gen_ai.model.v1")).findFirst().orElseThrow();
            var metric = scope.getMetricsList().stream()
                    .filter(m -> m.getName().equals("gen_ai.client.operation.duration")).findFirst().orElseThrow();
            assertEquals("gen_ai.client.operation.duration", metric.getName());
            assertEquals("s", metric.getUnit());
            Map<String, String> attrs = new LinkedHashMap<>();
            f.lastPoint().getAttributesList().forEach(a -> attrs.put(a.getKey(), a.getValue().getStringValue()));
            assertEquals(Map.of("gen_ai.operation.name", "chat", "gen_ai.request.model", "workflow-fixture-model"), attrs);
            assertSame(global, GlobalOpenTelemetry.get());
        }
    }

    @Test
    void syntheticModelDoesNotReachProviderOrInventAZeroDurationPoint() throws Exception {
        try (var f = new Fixture("synthetic-no-dispatch")) {
            Model model = f.models.get();
            Model synthetic = new Model(model.getModelClientConfig(), model.getModelConfig()) {
                @Override
                public java.util.concurrent.CompletionStage<AssistantMessage> invoke(
                        List<com.openjiuwen.core.foundation.llm.schema.BaseMessage> messages,
                        com.openjiuwen.core.foundation.llm.ModelInvokeOptions options) {
                    return java.util.concurrent.CompletableFuture.completedFuture(
                            AssistantMessage.builder().content("synthetic body").build());
                }
            };
            assertEquals("synthetic body", invoke(f.owner.observe(synthetic)).getContentAsString());
            f.flush();
            assertEquals(0, f.providerCalls.get());
            assertEquals(0, f.pointCountIfPresent());
        }
    }

    @Test
    void providerFailureRemainsFailureAndHasOneLogicalProviderMeasurement() throws Exception {
        try (var f = new Fixture("provider-error")) {
            f.providerStatus.set(500);
            assertThrows(Exception.class, () -> invoke(f.models.get()));
            assertTrue(f.providerCalls.get() >= 1);
            assertTrue(f.flush());
            assertEquals(1, f.lastPoint().getCount());
        }
    }

    @Test
    void concurrentActualFactoryCallsRemainTwoLogicalSamples() throws Exception {
        try (var f = new Fixture("concurrent-factory")) {
            CountDownLatch start = new CountDownLatch(1);
            ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
            List<Thread> threads = new ArrayList<>();
            for (int index = 0; index < 2; index++) {
                Thread worker = new Thread(() -> {
                    try {
                        assertTrue(start.await(5, TimeUnit.SECONDS));
                        assertEquals("factory body", invoke(f.models.get()).getContentAsString());
                    } catch (Throwable failure) {
                        errors.add(failure);
                    }
                }, "workflow-model-fixture-" + index);
                worker.start();
                threads.add(worker);
            }
            start.countDown();
            for (Thread worker : threads) {
                worker.join(Duration.ofSeconds(10).toMillis());
                assertFalse(worker.isAlive());
            }
            assertTrue(errors.isEmpty(), errors.toString());
            assertEquals(2, f.providerCalls.get());
            assertTrue(f.flush());
            assertEquals(2, f.lastPoint().getCount());
        }
    }

    @Test
    void nestedCanonicalWrappersDoNotDoubleCountTheSameProviderDispatch() throws Exception {
        try (var f = new Fixture("nested-owner")) {
            assertEquals("factory body", invoke(f.owner.observe(f.models.get())).getContentAsString());
            assertEquals(1, f.providerCalls.get());
            assertTrue(f.flush());
            assertEquals(1, f.lastPoint().getCount());
        }
    }

    @Test
    void closeIsIdempotentAndLaterModelUseKeepsTheOriginalBody() throws Exception {
        try (var f = new Fixture("closed-owner")) {
            f.owner.close();
            f.owner.close();
            assertFalse(f.models.get() instanceof NativeModelMeterObservation);
            assertEquals("factory body", invoke(f.models.get()).getContentAsString());
            assertEquals(1, f.providerCalls.get());
            assertEquals(0, f.pointCountIfPresent());
        }
    }

    @Test
    void modeIdentityVersionAndConflictingOwnerAreRejectedBeforeProviderUse() {
        Map<String, Object> valid = properties("http://127.0.0.1:9/v1/metrics");
        for (Map<String, Object> change : List.of(Map.<String, Object>of("workflow.bank.execution-mode", "deterministic"),
                Map.<String, Object>of("bank.genai-metrics.system-key", "wrong-system"),
                Map.<String, Object>of("bank.genai-metrics.source-version", "wrong-version"),
                Map.<String, Object>of("bank.genai-metrics.enabled", "true"))) {
            Map<String, Object> values = new LinkedHashMap<>(valid);
            values.putAll(change);
            assertThrows(IllegalArgumentException.class, () -> new WorkflowGenAiOwner(environment(values)));
        }
    }

    @Test
    void failedMetricExportDoesNotChangeProviderResultOrClaimHealthyDelivery() throws Exception {
        try (var f = new Fixture("exporter-error")) {
            f.metricStatus.set(500);
            assertEquals("factory body", invoke(f.models.get()).getContentAsString());
            // SDK collection completion is separate from exporter acceptance/health.
            assertTrue(f.flush());
            assertFalse(f.owner.exporting());
            assertTrue(f.metricCalls.get() >= 1);
            assertEquals(1, f.lastPoint().getCount());
        }
    }

    @Test
    void thinkingIsDefaultOffAndExplicitOptInPreservesResponseAndReasoning() throws Exception {
        try (var f = new Fixture("thinking-toggle")) {
            AssistantMessage defaultResponse = invoke(f.models.get());
            assertEquals("factory body", defaultResponse.getContentAsString());
            assertNull(defaultResponse.getReasoningContent());
            var defaultRequest = new ObjectMapper().readTree(Files.readAllBytes(f.evidence.resolve("provider-1.json")));
            assertTrue(defaultRequest.path("enable_thinking").isBoolean());
            assertFalse(defaultRequest.path("enable_thinking").booleanValue());

            Supplier<Model> enabled = WorkflowModelFactory.configured(f.base, "unused-fixture-key",
                    "workflow-fixture-model", true, model -> model);
            AssistantMessage enabledResponse = invoke(enabled.get());
            assertEquals("factory body", enabledResponse.getContentAsString());
            assertEquals("fixture reasoning", enabledResponse.getReasoningContent());
            var enabledRequest = new ObjectMapper().readTree(Files.readAllBytes(f.evidence.resolve("provider-2.json")));
            assertTrue(enabledRequest.path("enable_thinking").asBoolean());
            assertEquals(2, f.providerCalls.get());
        }
    }

    @Test
    void optionalOwnerIsReadWhenFactoryModelIsObtainedAfterConstruction() throws Exception {
        try (var f = new Fixture("lazy-owner")) {
            AtomicReference<WorkflowGenAiOwner> owner = new AtomicReference<>();
            var factory = WorkflowModelFactory.configured(f.base, "unused-fixture-key", "workflow-fixture-model",
                    model -> owner.get() == null ? model : owner.get().observe(model));
            Model unobserved = factory.get();
            assertEquals("factory body", invoke(unobserved).getContentAsString());
            assertTrue(f.owner.modelObservations().isEmpty());
            owner.set(f.owner);
            Model observed = factory.get();
            org.junit.jupiter.api.Assertions.assertNotSame(unobserved, observed);
            assertEquals("factory body", invoke(observed).getContentAsString());
            assertEquals(2, f.providerCalls.get());
            assertTrue(f.flush());
            assertEquals(1, f.lastPoint().getCount());
        }
    }

    private static AssistantMessage invoke(Model model) throws Exception {
        return model.invoke(List.of(new UserMessage("synthetic factory input")), null, null, null, null,
                null, null, null, null, Map.of());
    }

    private static StandardEnvironment environment(Map<String, Object> properties) {
        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("owned-fixture", properties));
        return environment;
    }

    private static Map<String, Object> properties(String endpoint) {
        return Map.of("workflow.bank.execution-mode", "agent", "workflow.bank.genai-metrics.enabled", "true",
                "bank.genai-metrics.source-version", "GENAI_MODEL_V1", "bank.genai-metrics.endpoint", endpoint,
                "bank.genai-metrics.system-key", "mobile-bank-jiuwen-java", "bank.genai-metrics.service-name",
                "mobile-bank-jiuwen-java-workflow", "bank.genai-metrics.producer-id", "workflow-fixture-1111-01",
                "OBS_INGEST_TOKEN", "");
    }

    static final class Fixture implements AutoCloseable {
        private static final ObjectMapper JSON = new ObjectMapper();
        final AtomicInteger providerCalls = new AtomicInteger();
        final AtomicInteger metricCalls = new AtomicInteger();
        final AtomicInteger providerStatus = new AtomicInteger(200);
        final AtomicInteger metricStatus = new AtomicInteger(200);
        final ConcurrentLinkedQueue<byte[]> payloads = new ConcurrentLinkedQueue<>();
        final HttpServer server;
        final WorkflowGenAiOwner owner;
        final Supplier<Model> models;
        final String base;
        final Path evidence;

        Fixture(String name) throws Exception {
            String evidenceDirectory = System.getProperty("bank.workflow.metric.evidence");
            evidence = evidenceDirectory == null
                    ? Files.createTempDirectory("workflow-genai-" + name)
                    : Files.createDirectory(Path.of(evidenceDirectory).resolve(name));
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/chat/completions", exchange -> {
                int number = providerCalls.incrementAndGet();
                byte[] input = exchange.getRequestBody().readAllBytes();
                Files.write(evidence.resolve("provider-" + number + ".json"), input);
                boolean enableThinking = false;
                try {
                    enableThinking = JSON.readTree(input).path("enable_thinking").asBoolean(false);
                } catch (Exception invalidRequest) {
                    throw new IllegalArgumentException("synthetic request JSON invalid", invalidRequest);
                }
                String response = enableThinking
                        ? "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"factory body\",\"reasoning_content\":\"fixture reasoning\"}}]}"
                        : "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"factory body\"}}]}";
                byte[] body = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(providerStatus.get(), body.length);
                try (var output = exchange.getResponseBody()) {
                    output.write(body);
                } finally {
                    exchange.close();
                }
            });
            server.createContext("/v1/metrics", exchange -> {
                int number = metricCalls.incrementAndGet();
                byte[] input = exchange.getRequestBody().readAllBytes();
                payloads.add(input);
                Files.write(evidence.resolve("metric-" + number + ".pb"), input);
                exchange.getResponseHeaders().set("Content-Type", "application/x-protobuf");
                exchange.sendResponseHeaders(metricStatus.get(), -1);
                exchange.close();
            });
            server.start();
            base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            owner = new WorkflowGenAiOwner(environment(properties(base + "/metrics")));
            models = WorkflowModelFactory.configured(base, "unused-fixture-key", "workflow-fixture-model", owner::observe);
        }

        boolean flush() {
            return owner.forceFlush().join(10, TimeUnit.SECONDS).isSuccess();
        }

        ExportMetricsServiceRequest lastPayload() throws Exception {
            byte[] last = payloads.stream().reduce((a, b) -> b).orElseThrow();
            return ExportMetricsServiceRequest.parseFrom(last);
        }

        HistogramDataPoint lastPoint() throws Exception {
            return lastPayload().getResourceMetricsList().stream().flatMap(r -> r.getScopeMetricsList().stream())
                    .flatMap(s -> s.getMetricsList().stream()).filter(m -> m.getName().equals("gen_ai.client.operation.duration"))
                    .flatMap(m -> m.getHistogram().getDataPointsList().stream()).findFirst().orElseThrow();
        }

        long pointCountIfPresent() throws Exception {
            if (payloads.isEmpty()) {
                return 0;
            }
            return lastPayload().getResourceMetricsList().stream().flatMap(r -> r.getScopeMetricsList().stream())
                    .flatMap(s -> s.getMetricsList().stream()).flatMap(m -> m.getHistogram().getDataPointsList().stream())
                    .mapToLong(HistogramDataPoint::getCount).sum();
        }

        @Override
        public void close() throws Exception {
            try {
                owner.close();
                JSON.writeValue(evidence.resolve("fixture.json").toFile(), Map.of("providerCalls", providerCalls.get(),
                        "metricHttpAttempts", metricCalls.get(), "providerHttpStatus", providerStatus.get(),
                        "metricHttpStatus", metricStatus.get(), "port", server.getAddress().getPort(),
                        "scope", "SYNTHETIC_LOCALHOST_PROVIDER_AND_METRICS_ONLY"));
            } finally {
                server.stop(0);
            }
        }
    }
}
