package com.mobileagent.app.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.retry.NonTransientAiException;
import org.slf4j.LoggerFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class ModelConfigRetryTest {

    @Test
    void domainModelUsesTheSpringConfiguredRetryTemplate() {
        ModelConfig config = new ModelConfig();
        RetryTemplate configured = new RetryTemplate();
        ReflectionTestUtils.setField(config, "retryTemplate", configured);

        ChatModel chatModel = config.domainChatModel(
                "http://127.0.0.1:18080",
                "local-test-key",
                "local-test-model");

        assertThat(chatModel).isInstanceOf(com.mobileagent.app.observability.InferenceTurnChatModel.class);
        Object delegate = ReflectionTestUtils.getField(chatModel, "delegate");
        assertThat(delegate).isInstanceOf(OpenAiChatModel.class);
        assertThat(ReflectionTestUtils.getField(delegate, "retryTemplate"))
                .isSameAs(configured);
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 401, 429, 503})
    void onlyIntentNonSuccessLogsSafeStatusAndPreservesSdkHandling(int status) throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("X-Upstream-Test", "fixture-header-marker");
                byte[] body = (status == 200 ? """
                        {"id":"fixture","created":1,"object":"chat.completion","model":"fixture-model",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"fixture-answer"},
                                      "finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                        """ : "{\"error\":\"fixture-upstream-body-marker\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        var logger = (Logger) LoggerFactory.getLogger(ModelConfig.class);
        var appender = new ListAppender<ILoggingEvent>();

        try {
            server.start();
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            String prompt = "fixture-prompt-marker";
            var config = new ModelConfig();
            var retry = RetryTemplate.builder().maxAttempts(2).notRetryOn(NonTransientAiException.class).build();
            ReflectionTestUtils.setField(config, "retryTemplate", retry);
            var baseline = config.domainChatModel(endpoint, "fixture-credential-marker", "fixture-model");
            var intent = config.intentChatModel(endpoint, "fixture-credential-marker", "fixture-model");
            appender.start();
            logger.addAppender(appender);

            if (status == 200) {
                assertThat(intent.call(prompt)).isEqualTo("fixture-answer");
                assertThat(requests).hasValue(1);
                assertThat(appender.list).isEmpty();
                return;
            }

            Throwable baselineError = catchThrowable(() -> baseline.call(prompt));
            int attempts = requests.getAndSet(0);
            assertThat(baselineError).hasMessageContaining("fixture-upstream-body-marker");
            assertThat(attempts).isEqualTo(status < 500 ? 1 : 2);
            assertThat(appender.list).isEmpty();

            Throwable intentError = catchThrowable(() -> intent.call(prompt));
            assertThat(intentError).isExactlyInstanceOf(baselineError.getClass()).hasMessage(baselineError.getMessage());
            assertThat(requests).hasValue(attempts);
            assertThat(appender.list).hasSize(attempts).allSatisfy(event -> {
                assertThat(event.getFormattedMessage()).isEqualTo("[ModelConfig] Upstream response role=intent status=" + status);
                assertThat(event.getThrowableProxy()).isNull();
            });
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            server.stop(0);
        }
    }
}
