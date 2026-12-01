package com.bankdemo.jiuwen.workflow;

import static org.junit.jupiter.api.Assertions.*;

import com.bankdemo.jiuwen.result.meter.TtftMeterFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** End-to-end streaming SSE -> ProviderStreamMessageModel -> WorkflowModelObservation CoT unit tests. */
class ProviderStreamCotObservationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void streamingBodyToolAndTerminalStayIntactInEitherCaptureMode() throws Exception {
        List<String> sseChunks = List.of(
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"reasoning_content\":\"第一步分析风险，\"}}]}\n\n",
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"用户电话13812345678，\"}}]}\n\n",
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning\":\"密钥sk-abcdefgh1234。\"}}]}\n\n",
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{\\\"intent\\\":\\\"WEALTH_FILTER\\\",\"}}]}\n\n",
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\\"rewritten_input\\\":\\\"稳健理财\\\"}\"}}]}\n\n",
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call-1\",\"type\":\"function\",\"function\":{\"name\":\"query_products\",\"arguments\":\"{}\"}}]}}]}\n\n",
                "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":15,\"completion_tokens\":25,\"total_tokens\":40}}\n\n",
                "data: [DONE]\n\n"
        );
        try (var fixture = new SseFixture(sseChunks);
             var exporter = InMemorySpanExporter.create();
             var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
             var tracer = ObservedGraphTracer.forProvider(provider);
             var owner = new WorkflowGenAiOwner(TtftMeterFixture.create(), true)) {
            Model observed = WorkflowModelFactory.configured(fixture.baseUrl, "test-key", "qwen3.6-flash",
                    true, owner::observe).get();
            Span span = tracer.modelTracer().spanBuilder("layered-routing.model")
                    .setAttribute("gen_ai.operation.name", "chat").startSpan();
            AssistantMessage response;
            try (var scope = span.makeCurrent();
                 var lease = WorkflowFirstOutput.bind(span, observed, System.nanoTime() + TimeUnit.SECONDS.toNanos(10))) {
                List<com.openjiuwen.core.foundation.llm.schema.BaseMessage> messages = List.of(new UserMessage("看看稳健理财"));
                WorkflowModelObservation.request(span, observed, messages);
                response = observed.invoke(messages).toCompletableFuture().get(10, TimeUnit.SECONDS);
                WorkflowModelObservation.response(span, response);
            } finally {
                span.end();
            }

            JsonNode requestJson = JSON.readTree(fixture.requests.get(0));
            assertTrue(requestJson.path("stream").asBoolean());
            assertTrue(requestJson.path("enable_thinking").asBoolean());

            assertEquals("{\"intent\":\"WEALTH_FILTER\",\"rewritten_input\":\"稳健理财\"}", response.getContentAsString());
            assertFalse(response.getContentAsString().contains("第一步分析风险"));
            assertEquals(1, response.getToolCalls().size());
            var tool = response.getToolCalls().get(0);
            assertEquals("call-1", tool.getId());
            assertEquals("query_products", tool.getName());
            assertEquals("{}", tool.getArguments());
            assertEquals("tool_calls", response.getFinishReason());
            assertEquals("第一步分析风险，用户电话13812345678，密钥sk-abcdefgh1234。", response.getReasoningContent());

            SpanData spanData = exporter.getFinishedSpanItems().get(0);
            assertEquals("bank-workflow", spanData.getInstrumentationScopeInfo().getName());
            assertEquals("1.0.0", spanData.getInstrumentationScopeInfo().getVersion());

            String ordinaryResponse = spanData.getAttributes().get(AttributeKey.stringKey("ai.io.response"));
            assertNotNull(ordinaryResponse);
            assertTrue(ordinaryResponse.contains("WEALTH_FILTER"));
            assertFalse(ordinaryResponse.contains("第一步分析风险"));
            assertFalse(ordinaryResponse.contains("reasoning_content"));

            List<EventData> processEvents = spanData.getEvents().stream()
                    .filter(event -> "obs.process.record.v1".equals(event.getName()))
                    .toList();
            assertEquals(WorkflowModelObservationTest.captureEnabled() ? 1 : 0, processEvents.size());
            if (!WorkflowModelObservationTest.captureEnabled()) return;

            String wire = processEvents.get(0).getAttributes().get(AttributeKey.stringKey("obs.process.payload"));
            JsonNode payload = JSON.readTree(wire);
            assertEquals("JIUWEN_MODEL", payload.path("source_channel").asText());
            assertEquals("MODEL_STAGE", payload.path("source_kind").asText());
            assertEquals("REASONING_OBSERVED", payload.path("record_kind").asText());
            var data = payload.path("data");
            assertEquals("METADATA_ONLY", data.path("content_state").path("value").asText());
            assertEquals(1, data.path("observed_fragments").path("value").asInt());
            assertEquals(2, data.size());
            assertFalse(wire.contains("第一步分析风险"));
        }
    }

    @Test
    void streamingWithoutReasoningContentReturnsBodyWithoutFabricatingCotEvent() throws Exception {
        List<String> sseChunks = List.of(
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"普通回答第一段\"}}]}\n\n",
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"普通回答第二段\"},\"finish_reason\":\"stop\"}]}\n\n",
                "data: [DONE]\n\n"
        );
        try (var fixture = new SseFixture(sseChunks);
             var exporter = InMemorySpanExporter.create();
             var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
             var tracer = ObservedGraphTracer.forProvider(provider);
             var owner = new WorkflowGenAiOwner(TtftMeterFixture.create(), true)) {
            Model observed = WorkflowModelFactory.configured(fixture.baseUrl, "test-key", "qwen3.6-flash",
                    false, owner::observe).get();
            Span span = tracer.modelTracer().spanBuilder("product.interpret.model")
                    .setAttribute("gen_ai.operation.name", "chat").startSpan();
            AssistantMessage response;
            try (var scope = span.makeCurrent();
                 var lease = WorkflowFirstOutput.bind(span, observed, System.nanoTime() + TimeUnit.SECONDS.toNanos(10))) {
                List<com.openjiuwen.core.foundation.llm.schema.BaseMessage> messages = List.of(new UserMessage("产品解读"));
                WorkflowModelObservation.request(span, observed, messages);
                response = observed.invoke(messages).toCompletableFuture().get(10, TimeUnit.SECONDS);
                WorkflowModelObservation.response(span, response);
            } finally {
                span.end();
            }

            JsonNode requestJson = JSON.readTree(fixture.requests.get(0));
            assertTrue(requestJson.path("stream").asBoolean());
            assertFalse(requestJson.path("enable_thinking").asBoolean());

            assertEquals("普通回答第一段普通回答第二段", response.getContentAsString());
            assertTrue(response.getReasoningContent() == null || response.getReasoningContent().isBlank());

            SpanData spanData = exporter.getFinishedSpanItems().get(0);
            long cotEvents = spanData.getEvents().stream()
                    .filter(event -> "obs.process.record.v1".equals(event.getName()))
                    .count();
            assertEquals(0L, cotEvents);
        }
    }

    @Test
    void streamingOversizedAndSensitiveReasoningNeverBecomesReadableText() throws Exception {
        String prefix = "核对卡号6222021234567890、身份证110101199001011234、电话13900001234与密钥ak-testkey9988：";
        String filler = "推理过程分析产品风险与流动性。".repeat(220);
        List<String> sseChunks = List.of(
                "data: " + JSON.writeValueAsString(java.util.Map.of("choices", List.of(
                        java.util.Map.of("index", 0, "delta", java.util.Map.of("role", "assistant", "reasoning_content", prefix))))) + "\n\n",
                "data: " + JSON.writeValueAsString(java.util.Map.of("choices", List.of(
                        java.util.Map.of("index", 0, "delta", java.util.Map.of("reasoning_content", filler))))) + "\n\n",
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"安全正文\"},\"finish_reason\":\"stop\"}]}\n\n",
                "data: [DONE]\n\n"
        );
        try (var fixture = new SseFixture(sseChunks);
             var exporter = InMemorySpanExporter.create();
             var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
             var tracer = ObservedGraphTracer.forProvider(provider);
             var owner = new WorkflowGenAiOwner(TtftMeterFixture.create(), true)) {
            Model observed = WorkflowModelFactory.configured(fixture.baseUrl, "test-key", "qwen3.6-flash",
                    true, owner::observe).get();
            Span span = tracer.modelTracer().spanBuilder("bank.wealth-filter.understanding.model")
                    .setAttribute("gen_ai.operation.name", "chat").startSpan();
            AssistantMessage response;
            try (var scope = span.makeCurrent();
                 var lease = WorkflowFirstOutput.bind(span, observed, System.nanoTime() + TimeUnit.SECONDS.toNanos(10))) {
                List<com.openjiuwen.core.foundation.llm.schema.BaseMessage> messages = List.of(new UserMessage("理财筛选"));
                WorkflowModelObservation.request(span, observed, messages);
                response = observed.invoke(messages).toCompletableFuture().get(10, TimeUnit.SECONDS);
                WorkflowModelObservation.response(span, response);
            } finally {
                span.end();
            }

            assertEquals("安全正文", response.getContentAsString());

            SpanData spanData = exporter.getFinishedSpanItems().get(0);
            var events = spanData.getEvents().stream()
                    .filter(e -> "obs.process.record.v1".equals(e.getName())).toList();
            assertEquals(WorkflowModelObservationTest.captureEnabled() ? 1 : 0, events.size());
            if (WorkflowModelObservationTest.captureEnabled()) {
                String wire = events.get(0).getAttributes().get(AttributeKey.stringKey("obs.process.payload"));
                assertTrue(wire.getBytes(StandardCharsets.UTF_8).length <= 8 * 1024);
                var data = JSON.readTree(wire).path("data");
                assertEquals("METADATA_ONLY", data.path("content_state").path("value").asText());
                assertEquals(2, data.size());
                assertFalse(wire.contains(prefix));
                assertFalse(wire.contains("推理过程分析产品风险与流动性"));
            }
        }
    }

    private static final class SseFixture implements AutoCloseable {
        final HttpServer server;
        final String baseUrl;
        final List<String> requests = new CopyOnWriteArrayList<>();
        private final AtomicBoolean closed = new AtomicBoolean();

        SseFixture(List<String> sseChunks) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/chat/completions", exchange -> {
                byte[] requestBody = exchange.getRequestBody().readAllBytes();
                requests.add(new String(requestBody, StandardCharsets.UTF_8));
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                try (var output = exchange.getResponseBody()) {
                    for (String chunk : sseChunks) {
                        output.write(chunk.getBytes(StandardCharsets.UTF_8));
                        output.flush();
                    }
                } finally {
                    exchange.close();
                }
            });
            server.start();
            baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                server.stop(0);
            }
        }
    }
}
