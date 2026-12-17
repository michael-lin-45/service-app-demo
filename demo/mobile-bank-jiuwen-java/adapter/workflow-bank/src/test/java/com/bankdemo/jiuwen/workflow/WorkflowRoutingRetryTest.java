package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class WorkflowRoutingRetryTest {
    private static final BankLayeredIntentRouter.Context EMPTY = new BankLayeredIntentRouter.Context(null, null, null, List.of());
    private static final String VALID = "{\"intent_name\":\"WEALTH_INTERPRET\",\"rewritten_input\":\"基金519066怎么样？\"}";

    @Test void realCoreBlankThenObjectUsesOnlyTwoCallsAndOneSpanPerAttempt() throws Exception {
        exerciseHttp(List.of("", VALID), "WEALTH_INTERPRET", 2);
    }

    @Test void realCoreTwoBlanksRemainARetryableFailureWithoutReadingReasoning() throws Exception {
        exerciseHttp(List.of("", ""), "ROUTING_EMPTY_RESPONSE", 2);
    }

    @Test void twiceMalformedJsonUsesOnlyOneRetryAndFails() throws Exception {
        exerciseHttp(List.of("{broken", "{still-broken"), null, 2);
    }

    private void exerciseHttp(List<String> contents, String expected, int calls) throws Exception {
        var mapper = new ObjectMapper();
        var count = new AtomicInteger();
        var requests = new ArrayList<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            int number = count.getAndIncrement();
            String content = contents.get(Math.min(number, contents.size() - 1));
            byte[] bytes = mapper.writeValueAsBytes(Map.of("id", "local-response", "model", "intent-role",
                    "choices", List.of(Map.of("index", 0, "finish_reason", "stop", "message",
                            Map.of("role", "assistant", "content", content, "reasoning_content", "not a business response"))),
                    "usage", Map.of("prompt_tokens", 3, "completion_tokens", 2, "total_tokens", 5)));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        try (var exporter = InMemorySpanExporter.create(); var traces = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var env = new StandardEnvironment();
            env.getPropertySources().addFirst(new MapPropertySource("local-role", Map.of(
                    "models.intent.base-url", "http://127.0.0.1:" + server.getAddress().getPort(),
                    "models.intent.api-key", "local-test-key", "models.intent.model", "intent-role",
                    "models.thinking.roles.intent", "false")));
            var factory = WorkflowModelFactory.routing(env, "intent", "unused-base", "unused-key", "unused-chat-model", m -> m);
            var router = new BankLayeredIntentRouter(layer -> factory.get(), traces.get("retry-test"),
                    Map.of("WEALTH", Set.of("基金")), Map.of("WEALTH", Set.of("WEALTH_INTERPRET")), Map.of(), 5_000);
            if ("ROUTING_EMPTY_RESPONSE".equals(expected)) assertEquals(expected,
                    assertThrows(WorkflowAgentHost.Failure.class, () -> router.route("基金519066怎么样？", EMPTY)).getMessage());
            else if (expected == null) assertThrows(IllegalStateException.class, () -> router.route("基金519066怎么样？", EMPTY));
            else assertEquals(expected, router.route("基金519066怎么样？", EMPTY).intent().name());
            assertEquals(calls, count.get());
            assertEquals(calls, requests.size());
            for (var request : requests) {
                assertEquals("intent-role", request.path("model").asText());
                assertFalse(request.path("enable_thinking").asBoolean());
                assertEquals("system", request.path("messages").get(0).path("role").asText());
                assertEquals("user", request.path("messages").get(1).path("role").asText());
                assertEquals("基金519066怎么样？", request.path("messages").get(1).path("content").asText());
            }
            var spans = exporter.getFinishedSpanItems();
            var parent = spans.stream().filter(s -> s.getName().equals("L1-SubGraphRouter")).findFirst().orElseThrow();
            var attempts = spans.stream().filter(s -> s.getName().equals("layered-routing.model")).toList();
            assertEquals(calls, attempts.size());
            for (int i = 0; i < calls; i++) {
                var span = attempts.get(i);
                assertEquals((long) i + 1, span.getAttributes().get(AttributeKey.longKey("routing.model.attempt")));
                assertEquals(parent.getSpanId(), span.getParentSpanId());
                assertFalse(span.getAttributes().toString().contains("not a business response"));
            }
            assertEquals(expected == null ? "MALFORMED_JSON" : "EMPTY_CONTENT",
                    attempts.get(0).getAttributes().get(AttributeKey.stringKey("routing.parse.outcome")));
        } finally { server.stop(0); }
    }

    @Test void timeoutCancelsThePendingCallAndDoesNotRetry() {
        Model model = mock(Model.class);
        var future = new CompletableFuture<AssistantMessage>();
        when(model.invoke(any(List.class))).thenReturn(future);
        var router = shortDeadline(model);
        assertThrows(IllegalStateException.class, () -> router.route("基金519066怎么样？", EMPTY));
        assertTrue(future.isCancelled());
        verify(model, times(1)).invoke(any(List.class));
    }

    @Test void alreadyInterruptedDoesNotStartAModelCall() {
        Model model = mock(Model.class);
        try {
            Thread.currentThread().interrupt();
            assertThrows(IllegalStateException.class, () -> shortDeadline(model).route("基金519066怎么样？", EMPTY));
            assertTrue(Thread.currentThread().isInterrupted());
            verifyNoInteractions(model);
        } finally { Thread.interrupted(); }
    }

    @Test void cancelledFutureDoesNotStartASecondAttempt() {
        Model model = mock(Model.class);
        var future = new CompletableFuture<AssistantMessage>();
        future.cancel(true);
        when(model.invoke(any(List.class))).thenReturn(future);
        assertThrows(IllegalStateException.class, () -> shortDeadline(model).route("基金519066怎么样？", EMPTY));
        verify(model, times(1)).invoke(any(List.class));
    }

    @Test void transientSocketTimeoutRetriesOnceWhenBudgetRemainsAndRecordsReason() throws Exception {
        Model model = mock(Model.class);
        when(model.invoke(any(List.class))).thenReturn(
                CompletableFuture.failedFuture(new IllegalStateException("wrapped",
                        new java.net.SocketTimeoutException("Read timed out"))),
                CompletableFuture.completedFuture(AssistantMessage.builder().content(VALID).build()));
        try (var exporter = InMemorySpanExporter.create(); var traces = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var router = new BankLayeredIntentRouter(layer -> model, traces.get("retry-test"),
                    Map.of("WEALTH", Set.of("基金")), Map.of("WEALTH", Set.of("WEALTH_INTERPRET")),
                    Map.of(), 15_000L);
            assertEquals("WEALTH_INTERPRET", router.route("基金519066怎么样？", EMPTY).intent().name());
            verify(model, times(2)).invoke(any(List.class));
            var attempts = exporter.getFinishedSpanItems().stream()
                    .filter(s -> s.getName().equals("layered-routing.model")).toList();
            assertEquals(2, attempts.size());
            assertEquals("TRANSPORT_TIMEOUT",
                    attempts.get(1).getAttributes().get(AttributeKey.stringKey("routing.retry.reason")));
        }
    }

    @Test void modelFactoryAssignsTieredHeaderWaitBudgetPerLayer() {
        var env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("tiers", Map.of(
                "models.intent.base-url", "http://127.0.0.1:18080/v1",
                "models.intent.api-key", "test-key",
                "models.intent.model", "intent-model",
                "models.chat.base-url", "http://127.0.0.1:18080/v1",
                "models.chat.api-key", "test-key",
                "models.chat.model", "chat-model",
                "models.wealth-interpret.base-url", "http://127.0.0.1:18080/v1",
                "models.wealth-interpret.api-key", "test-key",
                "models.wealth-interpret.model", "interpret-model")));
        var routingCfg = WorkflowModelFactory.routing(env, "intent", "u", "k", "m", x -> x).get().getModelClientConfig();
        var chatCfg = WorkflowModelFactory.routing(env, "chat", "u", "k", "m", x -> x).get().getModelClientConfig();
        var productCfg = WorkflowModelFactory.productRole(env, "wealth-interpret", "u", "k", "m", x -> x).get().getModelClientConfig();
        var generalCfg = WorkflowModelFactory.configured("http://127.0.0.1:18080/v1", "test-key", "gen-model", x -> x).get().getModelClientConfig();

        assertEquals(10.0, routingCfg.getConnectTimeoutSeconds());
        assertEquals(600.0, routingCfg.getStreamIdleSeconds());
        assertEquals(45.0, routingCfg.getTimeout());
        assertTrue(routingCfg.isTimeoutExplicit());
        assertEquals(0, routingCfg.getMaxRetries());

        assertEquals(65.0, chatCfg.getTimeout());
        assertEquals(65.0, productCfg.getTimeout());
        assertEquals(0, productCfg.getMaxRetries());
        assertEquals(90.0, generalCfg.getTimeout());
    }

    @Test void historyRetainsItsMessageRolesAndTheCurrentUserIsSentExactlyOnce() {
        Model model = mock(Model.class);
        when(model.invoke(any(List.class))).thenReturn(CompletableFuture.completedFuture(
                AssistantMessage.builder().content(VALID).build()));
        var router = new BankLayeredIntentRouter(() -> model, io.opentelemetry.api.GlobalOpenTelemetry.getTracer("test"),
                Map.of("WEALTH", Set.of("基金")), Map.of("WEALTH", Set.of("WEALTH_INTERPRET")));
        router.route("基金519066怎么样？", new BankLayeredIntentRouter.Context(null, "WEALTH", null,
                List.of("旧问题", "旧回答")));
        @SuppressWarnings("unchecked") var captor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(model).invoke(captor.capture());
        @SuppressWarnings("unchecked") List<com.openjiuwen.core.foundation.llm.schema.BaseMessage> messages = captor.getValue();
        assertEquals(4, messages.size());
        assertInstanceOf(com.openjiuwen.core.foundation.llm.schema.SystemMessage.class, messages.get(0));
        assertInstanceOf(com.openjiuwen.core.foundation.llm.schema.UserMessage.class, messages.get(1));
        assertInstanceOf(AssistantMessage.class, messages.get(2));
        assertInstanceOf(com.openjiuwen.core.foundation.llm.schema.UserMessage.class, messages.get(3));
        assertEquals("基金519066怎么样？", messages.get(3).getContentAsString());
    }

    private BankLayeredIntentRouter shortDeadline(Model model) {
        return new BankLayeredIntentRouter(layer -> model, io.opentelemetry.api.GlobalOpenTelemetry.getTracer("test"),
                Map.of("WEALTH", Set.of("基金")), Map.of("WEALTH", Set.of("WEALTH_INTERPRET")), Map.of(), 30);
    }
}
