package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.JsonNode;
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
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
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

    @Test
    void fixedProfileGuardsActualModelFactoryCallAndStreamWithoutChangingReplies() throws Exception {
        var requests = new CopyOnWriteArrayList<String>();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                var request = JSON.readTree(exchange.getRequestBody());
                String model = request.path("model").asText();
                boolean stream = request.path("stream").asBoolean();
                requests.add((stream ? "stream:" : "call:") + model);
                boolean wrongEcho = request.toString().contains("WRONG_ECHO");
                String finalModel = wrongEcho ? "substituted" : model;
                String content = stream
                        ? fixedChunk(model, "{\"role\":\"assistant\",\"reasoning\":\"" + RAW_MARKER + "\"}", "null")
                          + fixedChunk(model, "{\"content\":\"answer\"}", "null")
                          + fixedChunk(finalModel, "{}", "\"stop\"") + "data: [DONE]\n\n"
                        : completion("stop", "{\"role\":\"assistant\",\"reasoning\":\"" + RAW_MARKER
                            + "\",\"content\":\"answer\"}").replace("\"model\":\"fixture\"", "\"model\":\"" + finalModel + "\"");
                byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        upstream.start();
        var exporter = InMemorySpanExporter.create();
        var meter = new SimpleMeterRegistry();
        try (var sdk = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            ObsChatModel.installReasoningTracer(sdk.get(SCOPE, "1"));
            var factory = new ModelConfig();
            var thinking = new ModelThinkingProperties();
            thinking.setRoles(Map.of("wealth-recommend", true));
            ReflectionTestUtils.setField(factory, "modelThinkingProperties", thinking);
            ReflectionTestUtils.setField(factory, "reasoningProvider", "sensenova");
            ReflectionTestUtils.setField(factory, "retryTemplate", new RetryTemplate());
            ReflectionTestUtils.setField(factory, "meterRegistry", meter);
            ReflectionTestUtils.setField(factory, "reasoningProfileId", "fixed-recommend");
            ReflectionTestUtils.setField(factory, "reasoningProfileRevision", "v1");
            ReflectionTestUtils.setField(factory, "reasoningProfileModel", "fixture");
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort();
            ReflectionTestUtils.setField(factory, "reasoningProfileEndpoint", base + "/v1/chat/completions");
            var model = factory.wealthRecommendChatModel(base, "test-only", "fixture");

            assertReplyAndObservation(model, new Prompt("positive"), exporter, true);
            assertReplyAndObservation(model, new Prompt("WRONG_ECHO"), exporter, false);
            var override = new Prompt(List.of(new UserMessage("override")), OpenAiChatOptions.builder().model("overridden").build());
            assertReplyAndObservation(model, override, exporter, false);
            ReflectionTestUtils.setField(factory, "reasoningProfileEndpoint", base + "/wrong/chat/completions");
            assertReplyAndObservation(factory.wealthRecommendChatModel(base, "test-only", "fixture"),
                    new Prompt("wrong-endpoint"), exporter, false);
            ReflectionTestUtils.setField(factory, "reasoningProfileRevision", "");
            assertReplyAndObservation(factory.wealthRecommendChatModel(base, "test-only", "fixture"),
                    new Prompt("incomplete-profile"), exporter, false);
            assertThat(requests).containsExactly("call:fixture", "stream:fixture", "call:fixture", "stream:fixture",
                    "call:overridden", "stream:overridden", "call:fixture", "stream:fixture", "call:fixture", "stream:fixture");
        } finally {
            ObsChatModel.installReasoningTracer(null);
            upstream.stop(0);
            meter.close();
        }
    }

    @Test
    void captureSwitchChangesNeitherRequestsNorVisibleBodyToolAndTerminal() throws Exception {
        var requests = new CopyOnWriteArrayList<JsonNode>();
        var tool = """
                {"id":"call-1","type":"function","function":{"name":"query_products","arguments":"{}"}}""";
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                var request = JSON.readTree(exchange.getRequestBody());
                requests.add(request);
                boolean streaming = request.path("stream").asBoolean();
                boolean callTool = request.path("messages").get(0).path("content").asText().equals("TOOL_FIXTURE");
                String finish = callTool ? "tool_calls" : "stop";
                String first = "{\"role\":\"assistant\",\"reasoning\":\"" + RAW_MARKER + "\"";
                String response = streaming
                        ? fixedChunk("fixture", first + "}", "null")
                          + fixedChunk("fixture", callTool
                                  ? "{\"tool_calls\":[" + tool.replace("{\"id\"", "{\"index\":0,\"id\"") + "]}"
                                  : "{\"content\":\"正常正文\"}", "null")
                          + fixedChunk("fixture", "{}", "\"" + finish + "\"") + "data: [DONE]\n\n"
                        : completion(finish, first + (callTool
                                  ? ",\"tool_calls\":[" + tool + "]}" : ",\"content\":\"正常正文\"}"));
                byte[] body = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", streaming ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        upstream.start();
        var exporter = InMemorySpanExporter.create();
        var meter = new SimpleMeterRegistry();
        try (var sdk = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            ObsChatModel.installReasoningTracer(sdk.get(SCOPE, "1"));
            var factory = new ModelConfig();
            var thinking = new ModelThinkingProperties();
            thinking.setRoles(Map.of("wealth-recommend", true));
            ReflectionTestUtils.setField(factory, "modelThinkingProperties", thinking);
            ReflectionTestUtils.setField(factory, "reasoningProvider", "sensenova");
            ReflectionTestUtils.setField(factory, "retryTemplate", new RetryTemplate());
            ReflectionTestUtils.setField(factory, "meterRegistry", meter);
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort();

            var on = exerciseCaptureArm(factory.wealthRecommendChatModel(base, "test-only", "fixture"));
            assertThat(reasoningEvents(exporter)).isEqualTo(4);
            ReflectionTestUtils.setField(factory, "reasoningCaptureEnabled", false);
            var off = exerciseCaptureArm(factory.wealthRecommendChatModel(base, "test-only", "fixture"));
            assertThat(reasoningEvents(exporter)).isEqualTo(4);

            assertThat(on).isEqualTo(off);
            assertThat(on.get(0)).containsExactly(new VisibleReply("正常正文", List.of(), "STOP"));
            assertThat(on.get(1)).anyMatch(reply -> "正常正文".equals(reply.text()));
            assertThat(on.get(1)).anyMatch(reply -> "stop".equalsIgnoreCase(reply.finish()));
            var expectedTool = new AssistantMessage.ToolCall("call-1", "function", "query_products", "{}");
            assertThat(on.get(2)).anyMatch(reply -> "tool_calls".equalsIgnoreCase(reply.finish()) && reply.tools().equals(List.of(expectedTool)));
            assertThat(on.get(3)).anyMatch(reply -> reply.tools().equals(List.of(expectedTool)));
            assertThat(on.get(3)).anyMatch(reply -> "tool_calls".equalsIgnoreCase(reply.finish()));

            assertThat(requests).hasSize(8).allSatisfy(request -> {
                assertThat(request.path("enable_thinking").asBoolean()).isTrue();
                assertThat(request.path("model").asText()).isEqualTo("fixture");
            });
            assertThat(requests.subList(0, 4)).containsExactlyElementsOf(requests.subList(4, 8));
            assertThat(exporter.getFinishedSpanItems()).hasSize(8).allSatisfy(
                    span -> assertThat(span.getInstrumentationScopeInfo().getName()).isEqualTo(SCOPE));
        } finally {
            ObsChatModel.installReasoningTracer(null);
            upstream.stop(0);
            meter.close();
        }
    }

    private static List<List<VisibleReply>> exerciseCaptureArm(org.springframework.ai.chat.model.ChatModel model) {
        var options = OpenAiChatOptions.builder().internalToolExecutionEnabled(false).build();
        var body = new Prompt("BODY_FIXTURE", options);
        var tool = new Prompt("TOOL_FIXTURE", options);
        return List.of(visible(List.of(model.call(body))), visible(model.stream(body).collectList().block(Duration.ofSeconds(10))),
                visible(List.of(model.call(tool))), visible(model.stream(tool).collectList().block(Duration.ofSeconds(10))));
    }

    private static List<VisibleReply> visible(List<ChatResponse> responses) {
        return responses.stream().flatMap(response -> response.getResults().stream()).map(result -> {
            var output = result.getOutput();
            assertThat(output.getMetadata().toString()).doesNotContain(RAW_MARKER);
            return new VisibleReply(output.getText(), output.getToolCalls(), result.getMetadata().getFinishReason());
        }).toList();
    }

    private record VisibleReply(String text, List<AssistantMessage.ToolCall> tools, String finish) { }

    private static void assertReplyAndObservation(org.springframework.ai.chat.model.ChatModel model, Prompt prompt,
                                                  InMemorySpanExporter exporter, boolean capture) {
        long before = reasoningEvents(exporter);
        assertThat(model.call(prompt).getResult().getOutput().getText()).isEqualTo("answer");
        assertThat(reasoningEvents(exporter) - before).isEqualTo(capture ? 1 : 0);
        var replies = model.stream(prompt).collectList().block(Duration.ofSeconds(10));
        assertThat(replies).anySatisfy(reply -> assertThat(reply.getResult().getOutput().getText()).isEqualTo("answer"));
        assertThat(replies).allSatisfy(reply -> assertThat(reply.getResult().getOutput().getMetadata().toString())
                .doesNotContain(RAW_MARKER));
        assertThat(reasoningEvents(exporter) - before).isEqualTo(capture ? 2 : 0);
    }

    private static long reasoningEvents(InMemorySpanExporter exporter) {
        return exporter.getFinishedSpanItems().stream().flatMap(span -> span.getEvents().stream())
                .filter(event -> "obs.process.record.v1".equals(event.getName()))
                .filter(event -> event.getAttributes().get(AttributeKey.stringKey("obs.process.payload"))
                        .contains("REASONING_OBSERVED")).count();
    }

    private static String fixedChunk(String model, String delta, String finish) {
        return "data: {\"id\":\"fixture\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + model
                + "\",\"choices\":[{\"index\":0,\"delta\":" + delta + ",\"finish_reason\":" + finish + "}]}\n\n";
    }

    /** Called in a separate TEST_ONLY JVM with the production javaagent and an isolated OTLP target. */
    public static void main(String[] args) throws Exception {
        var telemetry = GlobalOpenTelemetry.get();
        var tracers = new AgentTracers(telemetry);
        tracers.install();
        var root = tracers.app().spanBuilder("TEST_ONLY-recommendation-reasoning").startSpan();
        try (var scope = root.makeCurrent()) {
            assertThat(root.getSpanContext().isValid()).isTrue();
            if (args.length > 0 && "posthoc".equals(args[0])) {
                exercisePosthocModelFactory();
                System.out.println("TEST_ONLY_TRACE_ID=" + root.getSpanContext().getTraceId());
                return;
            }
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

    @Test
    void publishesOnlyAnApprovedPosthocExplanationFromTheRecommendationPath() throws Exception {
        var exporter = InMemorySpanExporter.create();
        try (var sdk = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            ObsChatModel.installReasoningTracer(sdk.get(SCOPE, "1"));
            try {
                exercisePosthocModelFactory();
                var spans = exporter.getFinishedSpanItems();
                var explanations = spans.stream()
                        .filter(s -> "wealth-recommend-posthoc-explanation".equals(s.getName())).toList();
                assertThat(explanations).hasSize(3);
                int published = 0;
                for (var span : explanations) {
                    if (span.getEvents().isEmpty()) continue;
                    published++;
                    assertThat(span.getInstrumentationScopeInfo().getName()).isEqualTo(SCOPE);
                    var cause = spans.stream().filter(s -> s.getSpanId().equals(span.getParentSpanId())).findFirst()
                            .orElseThrow();
                    assertThat(span.getTraceId()).isEqualTo(cause.getTraceId());
                    var source = JSON.readTree(cause.getEvents().get(0).getAttributes()
                            .get(AttributeKey.stringKey("obs.process.payload")));
                    var record = JSON.readTree(span.getEvents().get(0).getAttributes()
                            .get(AttributeKey.stringKey("obs.process.payload")));
                    assertThat(record.path("record_kind").asText()).isEqualTo("EXPLANATION_PUBLISHED");
                    assertThat(record.path("cause_record_id").asText()).isEqualTo(source.path("record_id").asText());
                    assertThat(source.path("data").size()).isEqualTo(3);
                    assertThat(record.path("data").size()).isEqualTo(1);
                    assertThat(record.path("data").path("public_explanation").path("value").asText())
                            .isEqualTo(PUBLIC_EXPLANATION);
                }
                assertThat(published).isEqualTo(2);
            } finally {
                ObsChatModel.installReasoningTracer(null);
            }
        }
    }

    private static final String PUBLIC_EXPLANATION =
            "产品查询采用「稳健」风险筛选。选择前请核对产品风险、期限和申赎条件。";

    private static void exercisePosthocModelFactory() throws Exception {
        var requests = new CopyOnWriteArrayList<com.fasterxml.jackson.databind.JsonNode>();
        var completed = new java.util.concurrent.CountDownLatch(1);
        var posthoc = new WealthPosthocExplanation();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            var request = JSON.readTree(exchange.getRequestBody());
            boolean explanation = "none".equals(request.path("reasoning_effort").asText());
            boolean stream = request.path("stream").asBoolean();
            String body;
            if (explanation) {
                requests.add(request);
                String text = request.toString().contains("保守") ? RAW_MARKER : PUBLIC_EXPLANATION;
                body = completion("stop", "{\"role\":\"assistant\",\"content\":\"" + text + "\"}");
            } else if (stream) {
                body = chunk("{\"role\":\"assistant\",\"reasoning\":\"" + RAW_MARKER + "\"}")
                        + chunk("{\"role\":\"assistant\",\"content\":\"正常正文\"}")
                        + "data: {\"id\":\"fixture\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                        + "\"model\":\"fixture\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n";
            } else if (request.has("tools") && !request.toString().contains("\"role\":\"tool\"")) {
                body = completion("tool_calls", """
                        {"role":"assistant","reasoning":"fixture trace only","tool_calls":[{"id":"fixture-tool",
                         "type":"function","function":{"name":"query_products","arguments":"{\\"riskLevel\\":\\"稳健\\"}"}}]}
                        """);
            } else {
                boolean noReasoning = request.toString().contains("NO_REASONING");
                body = completion("stop", "{\"role\":\"assistant\",\"content\":\"正常正文\""
                        + (noReasoning ? "" : ",\"reasoning\":\"" + RAW_MARKER + "\"") + "}");
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var response = exchange.getResponseBody()) {
                response.write(bytes);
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
            ReflectionTestUtils.setField(factory, "retryTemplate", new RetryTemplate());
            ReflectionTestUtils.setField(factory, "meterRegistry", meter);
            ReflectionTestUtils.setField(factory, "posthocExplanation", posthoc);
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort();
            var tool = new com.mobileagent.app.tools.WealthProductQueryTool(
                    new com.mobileagent.app.mock.MockBankingService());
            var stable = tool.call("{\"riskLevel\":\"稳健\"}");
            var conservative = tool.call("{\"riskLevel\":\"保守\"}");
            var disabled = factory.wealthRecommendChatModel(base, "test-only", "fixture");
            disabled.call(withTool(RAW_MARKER, stable));
            ReflectionTestUtils.setField(factory, "posthocExplanationEnabled", true);
            var enabled = factory.wealthRecommendChatModel(base, "test-only", "fixture");
            enabled.call(new Prompt(RAW_MARKER));
            enabled.call(withTool("NO_REASONING", stable));

            var agent = com.alibaba.cloud.ai.graph.agent.ReactAgent.builder().name("fixture-recommend")
                    .model(enabled).tools(tool).build();
            assertThat(agent.call(RAW_MARKER).getText()).isEqualTo("正常正文");
            enabled.call(withTool(RAW_MARKER, conservative));
            assertThat(enabled.stream(withTool(RAW_MARKER, stable)).collectList().block(Duration.ofSeconds(10)))
                    .anySatisfy(chunk -> assertThat(chunk.getResult().getOutput().getText()).isEqualTo("正常正文"));

            var executor = (java.util.concurrent.ThreadPoolExecutor) ReflectionTestUtils.getField(posthoc, "executor");
            executor.execute(completed::countDown);
            assertThat(completed.await(12, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(requests).hasSize(3).allSatisfy(request -> {
                assertThat(request.toString()).doesNotContain(RAW_MARKER, "正常正文", "稳利宝", "\"role\":\"tool\"");
                assertThat(request.path("stream").asBoolean()).isFalse();
                assertThat(request.path("enable_thinking").asBoolean()).isFalse();
            });
        } finally {
            posthoc.shutdown();
            meter.close();
            upstream.stop(0);
        }
    }

    private static Prompt withTool(String user, String result) {
        return new Prompt(List.of(new UserMessage(user), ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("fixture-tool", "query_products", result))).build()));
    }

    private static String completion(String finish, String message) {
        return "{\"id\":\"fixture\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"fixture\","
                + "\"choices\":[{\"index\":0,\"finish_reason\":\"" + finish + "\",\"message\":" + message + "}]}";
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
