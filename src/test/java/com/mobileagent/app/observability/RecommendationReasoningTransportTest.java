package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.config.ModelConfig;
import com.mobileagent.app.config.ModelThinkingProperties;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** Real HTTP transport with synthetic provider frames. No provider credentials or shared state. */
class RecommendationReasoningTransportTest {
    private static final String SCOPE = "saa-wealth-recommend";
    private static final String RAW_MARKER = "TEST_ONLY_PRIVATE_SOURCE_9471";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void scopesThinkingAndSummaryToRecommendationAndPreservesStreamingAnswers() throws Exception {
        var exporter = InMemorySpanExporter.create();
        try (var sdk = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            ObsChatModel.installReasoningTracer(sdk.get(SCOPE, "1"));
            try {
                exerciseModelFactory();
                assertSpans(exporter);
            } finally {
                ObsChatModel.installReasoningTracer(null);
            }
        }
    }

    /** Called in a separate TEST_ONLY JVM with the production javaagent and an isolated OTLP target. */
    public static void main(String[] args) throws Exception {
        var telemetry = GlobalOpenTelemetry.get();
        var tracers = new AgentTracers(telemetry);
        tracers.install();
        var root = tracers.app().spanBuilder("TEST_ONLY-recommendation-reasoning").startSpan();
        try (var scope = root.makeCurrent()) {
            assertThat(root.getSpanContext().isValid()).isTrue();
            exerciseModelFactory();
            new com.mobileagent.app.tools.WealthProductQueryTool(new com.mobileagent.app.mock.MockBankingService(), true)
                    .call("{\"riskLevel\":\"稳健\"}");
            System.out.println("TEST_ONLY_TRACE_ID=" + root.getSpanContext().getTraceId());
        } catch (Exception | AssertionError error) {
            root.setStatus(StatusCode.ERROR);
            throw error;
        } finally {
            root.end();
        }
    }

    private static void exerciseModelFactory() throws Exception {
        List<Boolean> thinkingFlags = new CopyOnWriteArrayList<>();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            var request = JSON.readTree(exchange.getRequestBody());
            thinkingFlags.add(request.path("enable_thinking").asBoolean());
            boolean streaming = request.path("stream").asBoolean();
            String reasoning = RAW_MARKER + " 风险等级与回撤";
            String message = "{\"role\":\"assistant\",\"content\":\"正常正文\"}";
            String response = streaming
                    ? chunk("{\"role\":\"assistant\",\"reasoning\":\"" + reasoning + "\"}")
                            + chunk(message) + "data: [DONE]\n\n"
                    : "{\"id\":\"fixture\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"fixture\","
                            + "\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":"
                            + "{\"role\":\"assistant\",\"content\":\"正常正文\",\"reasoning\":\"" + reasoning + "\"}}]}";
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", streaming ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var body = exchange.getResponseBody()) {
                body.write(bytes);
            }
        });
        upstream.start();
        var meter = new SimpleMeterRegistry();
        try {
            var thinking = new ModelThinkingProperties();
            thinking.setRoles(Map.of("wealth-recommend", true));
            var factory = new ModelConfig();
            ReflectionTestUtils.setField(factory, "modelThinkingProperties", thinking);
            ReflectionTestUtils.setField(factory, "reasoningProvider", "sensenova");
            ReflectionTestUtils.setField(factory, "summaryImplementationRef", "a".repeat(64));
            ReflectionTestUtils.setField(factory, "retryTemplate", new RetryTemplate());
            ReflectionTestUtils.setField(factory, "meterRegistry", meter);
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort();
            var recommend = factory.wealthRecommendChatModel(base, "test-only", "fixture");
            var interpret = factory.wealthInterpretChatModel(base, "test-only", "fixture");
            var formatter = factory.wealthRecommendChatClient(base, "test-only", "fixture");
            assertThat(recommend.call(new Prompt("合成推荐")).getResult().getOutput().getText()).isEqualTo("正常正文");
            var response = recommend.stream(new Prompt("合成推荐"));
            for (int subscription = 0; subscription < 2; subscription++) {
                assertThat(response.collectList().block(Duration.ofSeconds(10)))
                        .anySatisfy(chunk -> assertThat(chunk.getResult().getOutput().getText()).isEqualTo("正常正文"));
            }
            assertThat(interpret.call(new Prompt("合成解读")).getResult().getOutput().getText()).isEqualTo("正常正文");
            assertThat(formatter.prompt("合成重述").stream().content().collectList().block(Duration.ofSeconds(10)))
                    .contains("正常正文");
            assertThat(thinkingFlags).containsExactly(true, true, true, false, false);
        } finally {
            meter.close();
            upstream.stop(0);
        }
    }

    private static void assertSpans(InMemorySpanExporter exporter) throws Exception {
        var spans = exporter.getFinishedSpanItems();
        assertThat(spans).hasSize(3);
        assertThat(spans.stream().map(span -> span.getSpanContext().getSpanId()).distinct()).hasSize(3);
        for (var span : spans) {
            assertThat(span.getInstrumentationScopeInfo().getName()).isEqualTo(SCOPE);
            assertThat(span.getEvents()).hasSize(1);
            var event = span.getEvents().get(0);
            assertThat(event.getName()).isEqualTo("obs.process.record.v1");
            String wire = event.getAttributes().get(AttributeKey.stringKey("obs.process.payload"));
            assertThat(wire).doesNotContain(RAW_MARKER);
            var payload = JSON.readTree(wire);
            assertThat(payload.path("implementation_ref").asText()).isEqualTo("a".repeat(64));
            var data = payload.path("data");
            assertThat(data.path("observed_fragments").path("value").asInt()).isEqualTo(1);
            assertThat(data.path("content_source").path("value").asText()).isEqualTo("CAPTURE_SUMMARY");
            assertThat(data.path("content_text").path("value").asText()).isEqualTo("推理片段提及：风险承受能力、波动风险。");
        }
    }

    private static String chunk(String delta) {
        return "data: {\"id\":\"fixture\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"fixture\","
                + "\"choices\":[{\"index\":0,\"delta\":" + delta + "}]}\n\n";
    }
}
