package com.mobileagent.app.observability;

import com.mobileagent.app.config.ModelConfig;
import com.mobileagent.app.config.ModelThinkingProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SenseNovaReasoningSseReaderTest {
    private static final String MODEL = "sensenova-6.8-flash-lite";
    private static final String PRIVATE_MARKER = "合成推理标记";
    private HttpServer server;
    private String endpoint;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                var request = new ObjectMapper().readTree(exchange.getRequestBody());
                if (!request.path("stream").asBoolean()) {
                    byte[] body = ("{\"id\":\"test\",\"model\":\"" + MODEL + "\",\"choices\":["
                            + "{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"合成正文\",\"reasoning\":\""
                            + PRIVATE_MARKER + "\"},\"finish_reason\":\"stop\"},"
                            + "{\"index\":1,\"message\":{\"role\":\"assistant\",\"reasoning_content\":\"canonical\","
                            + "\"reasoning\":\"ignored alias\"},\"finish_reason\":\"stop\"}]}")
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=UTF-8");
                exchange.sendResponseHeaders(200, 0);
                var output = exchange.getResponseBody();
                output.write(frame("{\"role\":\"assistant\",\"reasoning\":\"" + PRIVATE_MARKER + "\"}"));
                output.flush();
                output.write(frame("{\"reasoning\":\"ignored alias\",\"reasoning_content\":\"canonical\"}"));
                output.write(frame("{\"content\":\"合成正文\"}"));
                output.write("data: [DONE]\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void configuredSdkMapsProviderFieldWhileTapSeesOriginal() {
        var sink = new ReasoningCapture.Sink(ReasoningCapture.Provider.SENSENOVA, true, false);
        var results = config(true).wealthRecommendChatModel(endpoint, "loopback", MODEL)
                .stream(new Prompt("synthetic")).contextWrite(ctx -> ReasoningCapture.attach(ctx, sink))
                .collectList().block(Duration.ofSeconds(10));

        assertThat(reasoning(results)).containsExactly(PRIVATE_MARKER, "canonical");
        assertThat(body(results)).isEqualTo("合成正文");
        assertThat(sink.snapshot().fragments()).isEqualTo(2);
    }

    @Test
    void blockingSdkDecoderMapsAliasAndKeepsExplicitCanonicalField() {
        var client = RestClient.builder();
        SenseNovaReasoningCallCodec.configure(client);
        var api = OpenAiApi.builder().baseUrl(endpoint).apiKey("loopback").restClientBuilder(client).build();
        var input = new OpenAiApi.ChatCompletionMessage("synthetic", OpenAiApi.ChatCompletionMessage.Role.USER);
        var request = new OpenAiApi.ChatCompletionRequest(List.of(input), MODEL, 0.0, false);

        var response = api.chatCompletionEntity(request).getBody();

        assertThat(response).isNotNull();
        assertThat(response.choices()).extracting(choice -> choice.message().reasoningContent())
                .containsExactly(PRIVATE_MARKER, "canonical");
        assertThat(response.choices().get(0).message().content()).isEqualTo("合成正文");
    }

    @Test
    void thinkingOffDoesNotAliasProviderField() {
        var sink = new ReasoningCapture.Sink(ReasoningCapture.Provider.SENSENOVA, true, false);
        var results = config(false).wealthRecommendChatModel(endpoint, "loopback", MODEL)
                .stream(new Prompt("synthetic")).contextWrite(ctx -> ReasoningCapture.attach(ctx, sink))
                .collectList().block(Duration.ofSeconds(10));

        assertThat(reasoning(results)).containsExactly("canonical");
        assertThat(body(results)).isEqualTo("合成正文");
    }

    @Test
    void applicationStreamStripsSdkReasoningBeforeBusinessConsumers() {
        var config = config(true);
        var registry = new SimpleMeterRegistry();
        try {
            ReflectionTestUtils.setField(config, "meterRegistry", registry);
            var results = config.wealthRecommendChatModel(endpoint, "loopback", MODEL)
                    .stream(new Prompt("synthetic")).collectList().block(Duration.ofSeconds(10));

            assertThat(reasoning(results)).isEmpty();
            assertThat(body(results)).isEqualTo("合成正文");
        } finally {
            registry.close();
        }
    }

    private static ModelConfig config(boolean thinking) {
        var config = new ModelConfig();
        var properties = new ModelThinkingProperties();
        properties.setRoles(Map.of("wealth-recommend", thinking));
        ReflectionTestUtils.setField(config, "modelThinkingProperties", properties);
        ReflectionTestUtils.setField(config, "reasoningProvider", "sensenova");
        ReflectionTestUtils.setField(config, "retryTemplate", RetryTemplate.builder().maxAttempts(1).build());
        return config;
    }

    private static byte[] frame(String delta) {
        return ("data: {\"id\":\"test\",\"model\":\"" + MODEL + "\",\"choices\":[{\"index\":0,\"delta\":"
                + delta + "}]}\r\n\r\n").getBytes(StandardCharsets.UTF_8);
    }

    private static List<String> reasoning(List<ChatResponse> responses) {
        return responses.stream().flatMap(response -> response.getResults().stream())
                .map(result -> result.getOutput().getMetadata().get("reasoningContent"))
                .filter(value -> value instanceof String text && !text.isEmpty())
                .map(String.class::cast).toList();
    }

    private static String body(List<ChatResponse> responses) {
        return responses.stream().flatMap(response -> response.getResults().stream())
                .map(result -> result.getOutput().getText()).filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.joining());
    }
}
