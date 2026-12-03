package com.mobileagent.app.controller;

import java.util.List;

import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.domain.DomainHandler;
import com.mobileagent.app.infrastructure.SseOutputAdapter;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.observability.AnswerPresentedPublisher;
import com.mobileagent.app.observability.BankTurnIdentity;
import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.observability.ObservabilityMetrics;
import com.mobileagent.app.observability.SessionBridge;
import com.mobileagent.app.observability.TurnLifecycleMetrics;
import com.mobileagent.app.router.domain.DomainRouter;
import com.mobileagent.app.router.registry.DomainServiceRegistry;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemoryLogRecordExporter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BankControllerObservabilityTest {

    private DomainRouter domainRouter;
    private DomainServiceRegistry domainServiceRegistry;
    private MemorySessionStateStoreAdapter sessionStore;
    private SseOutputAdapter sseAdapter;
    private SessionBridge sessionBridge;
    private MetricsRegistry metricsRegistry;
    private TurnLifecycleMetrics turnLifecycleMetrics;
    private BankController controller;

    @BeforeEach
    void setUp() {
        domainRouter = mock(DomainRouter.class);
        domainServiceRegistry = mock(DomainServiceRegistry.class);
        sessionStore = mock(MemorySessionStateStoreAdapter.class);
        sseAdapter = mock(SseOutputAdapter.class);
        sessionBridge = mock(SessionBridge.class);
        when(sessionBridge.freezeAcceptedTurn(any(), any(), any(), any())).thenCallRealMethod();
        metricsRegistry = mock(MetricsRegistry.class);
        turnLifecycleMetrics = mock(TurnLifecycleMetrics.class);

        controller = new BankController(
                domainRouter,
                domainServiceRegistry,
                sessionStore,
                sseAdapter,
                mock(ObservabilityMetrics.class),
                sessionBridge,
                metricsRegistry,
                turnLifecycleMetrics);

        DomainHandler handler = mock(DomainHandler.class);
        when(domainRouter.route(
                eq("session-1"), eq("hello"), ArgumentMatchers.<Set<String>>any()))
                .thenReturn(new DomainRouter.DomainResult("CHAT", null, "test"));
        when(domainServiceRegistry.getHandler("CHAT")).thenReturn(handler);
        when(handler.handle("session-1", "hello"))
                .thenReturn(Flux.just(StreamChunk.complete("CHAT", "world")));
        when(turnLifecycleMetrics.instrument(any(), any(), any(), any()))
                .thenAnswer(invocation -> invocation.getArgument(1));
    }

    @Test
    void terminalLogAndGovernedOutcomeUseTheSameAcceptedTurnFromPublicChatPath() {
        var publisher = mock(AnswerPresentedPublisher.class);
        var acceptedFirst = new CompletableFuture<Boolean>();
        when(publisher.publishAcceptedQuestion(any(), any(), any(), any()))
                .thenReturn(acceptedFirst)
                .thenReturn(CompletableFuture.completedFuture(false));
        ReflectionTestUtils.setField(controller, "answerPresentedPublisher", publisher);
        String hook = "bank-turn-log-test";
        GlobalOpenTelemetry.resetForTest();
        InMemoryLogRecordExporter exporter = InMemoryLogRecordExporter.create();
        try (SdkLoggerProvider provider = SdkLoggerProvider.builder()
                .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter)).build()) {
            OpenTelemetrySdk.builder().setLoggerProvider(provider).buildAndRegisterGlobal();
            Schedulers.onScheduleHook(hook, task -> Context.current().wrap(task));
            when(sseAdapter.toJson(any())).thenAnswer(invocation -> {
                Flux<StreamChunk> pipeline = invocation.getArgument(0);
                return pipeline.filter(StreamChunk::isTerminal).last().block(Duration.ofSeconds(5));
            });
            String traceA = "10100000000000000000000000000001";
            String traceB = "20200000000000000000000000000002";
            String mobileTurn = "t-1796123482289-osx6tb";
            try (var ignored = sampledSpan(traceA, "1010000000000001").makeCurrent()) {
                var result = (StreamChunk) controller.chat("session-1", Map.of(
                        "message", "hello", "turnId", mobileTurn, "userId", "visitor-one",
                        "suggestionId", "suggestion-one", "exposureId", "exposure-one"),
                        MediaType.APPLICATION_JSON_VALUE, new MockHttpServletResponse());
                assertThat(result.getServerTurnId()).isEqualTo(mobileTurn);
                assertThat(result.getServerTraceId()).isEqualTo(traceA);
                controller.chat("session-1", Map.of("message", "", "turnId", "rejected-turn"),
                        MediaType.APPLICATION_JSON_VALUE, new MockHttpServletResponse());
            }
            try (var ignored = sampledSpan(traceB, "2020000000000002").makeCurrent()) {
                var result = (StreamChunk) controller.chat("session-1",
                        Map.of("message", "hello", "turn_id", "turn-next", "user_id", "visitor-two"),
                        MediaType.APPLICATION_JSON_VALUE, new MockHttpServletResponse());
                assertThat(result.getServerTurnId()).isEqualTo("turn-next");
                assertThat(result.getServerTraceId()).isEqualTo(traceB);
            }

            verify(sessionBridge, timeout(2000).times(2)).reportFrozenSession(
                    any(), any(), any(), any(), any(), anyDouble(), anyLong(), any(), any(),
                    org.mockito.ArgumentMatchers.anyBoolean(), any(), any(), any());
            var firstTurn = new BankTurnIdentity("session-1", mobileTurn, traceA, traceA);
            var secondTurn = new BankTurnIdentity("session-1", "turn-next", traceB, traceB);
            verify(publisher, times(2)).publishAcceptedQuestion(any(), any(), any(), any());
            verify(publisher).publishAcceptedQuestion(firstTurn, "visitor-one", "suggestion-one", "exposure-one");
            verify(publisher).publishAcceptedQuestion(secondTurn, "visitor-two", null, null);
            verify(publisher, never()).publishTerminalOutcome(any(), any(), any(), any());
            acceptedFirst.complete(true);
            verify(publisher).publishTerminalOutcome(firstTurn, "visitor-one", "chitchat", null);
            verify(publisher, times(1)).publishTerminalOutcome(any(), any(), any(), any());

            assertThat(exporter.getFinishedLogRecordItems()).extracting(record ->
                    List.of(record.getAttributes().get(AttributeKey.stringKey("session.id")),
                            record.getAttributes().get(AttributeKey.stringKey("turn.id")),
                            record.getSpanContext().getTraceId(),
                            record.getSpanContext().getSpanId()))
                    .containsExactlyInAnyOrder(List.of("session-1", mobileTurn, traceA, "1010000000000001"),
                            List.of("session-1", "turn-next", traceB, "2020000000000002"));
        } finally {
            Schedulers.resetOnScheduleHook(hook);
            GlobalOpenTelemetry.resetForTest();
        }
    }

    private static Span sampledSpan(String traceId, String spanId) {
        return Span.wrap(SpanContext.create(traceId, spanId, TraceFlags.getSampled(), TraceState.getDefault()));
    }

    @Test
    void jsonUsesSharedLifecycleWithoutServerClientOrFabricatedBusinessMetrics() {
        when(sseAdapter.toJson(any())).thenAnswer(invocation -> {
            Flux<StreamChunk> pipeline = invocation.getArgument(0);
            return pipeline.filter(StreamChunk::isTerminal)
                    .last()
                    .map(StreamChunk::toWorkflowOutput)
                    .block();
        });

        MockHttpServletResponse response = new MockHttpServletResponse();
        Object output = controller.chat(
                "session-1",
                Map.of("message", "hello"),
                MediaType.APPLICATION_JSON_VALUE,
                response);

        assertThat(output).isNotNull();
        assertThat(response.getContentType()).startsWith(MediaType.APPLICATION_JSON_VALUE);
        verify(turnLifecycleMetrics).instrument(eq("session-1"), any(), any(), any());
        verify(metricsRegistry).recordCatalogCounter("AGT-001", 1);
        verify(metricsRegistry).recordCatalogCounter("REL-016", 1);
        verify(metricsRegistry).recordCatalogCounter("USG-003", 1, "modality", "text", "channel", "app");
        verify(metricsRegistry, never()).recordCatalogDuration(eq("RUN-001"), anyLong());
        verify(metricsRegistry, never()).recordCatalogCounter(eq("BUS-001"), anyDouble(), any(), any(), any(), any());
        verify(metricsRegistry, never()).recordCatalogCounter(eq("BUS-002"), anyDouble());
        verify(metricsRegistry, never()).recordCatalogCounter(eq("AGT-016"), anyDouble());
        verify(metricsRegistry, never()).recordCatalogDuration(eq("AGT-017"), anyLong());
    }

    @Test
    void sseUsesTheSameLifecycleWrapper() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        SseEmitter emitter = new SseEmitter();
        when(sseAdapter.toSse(any(), eq(response))).thenReturn(emitter);

        Object output = controller.chat(
                "session-1",
                Map.of("message", "hello"),
                MediaType.TEXT_EVENT_STREAM_VALUE,
                response);

        assertThat(output).isSameAs(emitter);
        verify(sseAdapter).toSse(any(), eq(response));
    }

    @Test
    void expensivePipelineConstructionWaitsForLifecycleSubscription() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(sseAdapter.toSse(any(), eq(response))).thenReturn(new SseEmitter());

        controller.chat(
                "session-1",
                Map.of("message", "hello"),
                MediaType.TEXT_EVENT_STREAM_VALUE,
                response);

        verifyNoInteractions(turnLifecycleMetrics);
        verifyNoInteractions(domainRouter);
    }

    @Test
    void subscriptionDoesNotBlockTheSseRequestThreadDuringSynchronousRouting() throws Exception {
        CountDownLatch routeEntered = new CountDownLatch(1);
        CountDownLatch releaseRoute = new CountDownLatch(1);
        when(domainRouter.route(
                eq("session-1"), eq("hello"), ArgumentMatchers.<Set<String>>any()))
                .thenAnswer(invocation -> {
                    routeEntered.countDown();
                    releaseRoute.await(2, TimeUnit.SECONDS);
                    return new DomainRouter.DomainResult("CHAT", null, "test");
                });
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(sseAdapter.toSse(any(), eq(response))).thenReturn(new SseEmitter());
        controller.chat(
                "session-1",
                Map.of("message", "hello"),
                MediaType.TEXT_EVENT_STREAM_VALUE,
                response);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Flux<StreamChunk>> sourceCaptor = ArgumentCaptor.forClass(Flux.class);
        verify(sseAdapter).toSse(sourceCaptor.capture(), eq(response));

        CompletableFuture<Void> subscribeCall = CompletableFuture.runAsync(
                () -> sourceCaptor.getValue().subscribe());
        try {
            assertThat(routeEntered.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(subscribeCall).succeedsWithin(Duration.ofMillis(500));
        } finally {
            releaseRoute.countDown();
        }
    }

    @Test
    void blankMessageDoesNotOpenTurnLifecycleOrCountAcceptedTurns() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        Object json = controller.chat(
                "session-1",
                Map.of("message", "   "),
                MediaType.APPLICATION_JSON_VALUE,
                response);
        assertThat(json).isNotNull();
        assertThat(response.getContentType()).startsWith(MediaType.APPLICATION_JSON_VALUE);
        verifyNoInteractions(turnLifecycleMetrics);
        verify(metricsRegistry, never()).recordCatalogCounter("AGT-001", 1);
        verify(metricsRegistry, never()).recordCatalogCounter("REL-016", 1);
        verify(metricsRegistry, never()).recordCatalogCounter("USG-003", 1, "modality", "text", "channel", "app");

        MockHttpServletResponse sseResponse = new MockHttpServletResponse();
        SseEmitter emitter = new SseEmitter();
        when(sseAdapter.toSse(any(), eq(sseResponse))).thenReturn(emitter);
        Object sse = controller.chat(
                "session-1",
                Map.of(),
                MediaType.TEXT_EVENT_STREAM_VALUE,
                sseResponse);
        assertThat(sse).isSameAs(emitter);
        verify(sseAdapter).toSse(any(), eq(sseResponse));
        verifyNoInteractions(turnLifecycleMetrics);
    }

    @Test
    void forceErrorTokenOpensTurnLifecycleAsErrorWithoutCallingDomainRouter() {
        org.springframework.test.util.ReflectionTestUtils.setField(
                controller, "forceErrorToken", "__e2e006_provider_error__");
        when(sseAdapter.toJson(any())).thenAnswer(invocation -> {
            Flux<StreamChunk> pipeline = invocation.getArgument(0);
            return pipeline.filter(StreamChunk::isTerminal)
                    .last()
                    .map(StreamChunk::toWorkflowOutput)
                    .block();
        });

        MockHttpServletResponse response = new MockHttpServletResponse();
        Object json = controller.chat(
                "session-1",
                Map.of("message", "__e2e006_provider_error__"),
                MediaType.APPLICATION_JSON_VALUE,
                response);

        assertThat(json).isNotNull();
        assertThat(json.toString()).contains("聊天服务暂时不可用");
        assertThat(response.getContentType()).startsWith(MediaType.APPLICATION_JSON_VALUE);
        verify(turnLifecycleMetrics).instrument(eq("session-1"), any(), any(), any());
        verify(metricsRegistry).recordCatalogCounter("AGT-001", 1);
        verify(metricsRegistry).recordCatalogCounter("REL-016", 1);
        verifyNoInteractions(domainRouter);
    }

    @Test
    void keywordHandoffRecordsBus001ForEveryMatchingTurnRegardlessOfSession() {
        when(sseAdapter.toJson(any())).thenAnswer(invocation -> {
            Flux<StreamChunk> pipeline = invocation.getArgument(0);
            return pipeline.filter(StreamChunk::isTerminal)
                    .last()
                    .map(StreamChunk::toWorkflowOutput)
                    .block();
        });
        DomainHandler handler = mock(DomainHandler.class);
        when(domainRouter.route(eq("session-handoff"), eq("人工"), ArgumentMatchers.<Set<String>>any()))
                .thenReturn(new DomainRouter.DomainResult("CHAT", null, "test"));
        when(domainRouter.route(eq("session-handoff"), eq("转客服"), ArgumentMatchers.<Set<String>>any()))
                .thenReturn(new DomainRouter.DomainResult("CHAT", null, "test"));
        when(domainRouter.route(eq("session-other"), eq("人工客服"), ArgumentMatchers.<Set<String>>any()))
                .thenReturn(new DomainRouter.DomainResult("CHAT", null, "test"));
        when(domainRouter.route(eq("session-other"), eq("请转人工客服，也转客服"), ArgumentMatchers.<Set<String>>any()))
                .thenReturn(new DomainRouter.DomainResult("CHAT", null, "test"));
        when(domainServiceRegistry.getHandler("CHAT")).thenReturn(handler);
        when(handler.handle(any(), any()))
                .thenReturn(Flux.just(StreamChunk.complete("CHAT", "ok")));
        when(turnLifecycleMetrics.instrument(any(), any(), any(), any()))
                .thenAnswer(invocation -> invocation.getArgument(1));

        MockHttpServletResponse response = new MockHttpServletResponse();
        controller.chat(
                "session-handoff",
                Map.of("message", "人工"),
                MediaType.APPLICATION_JSON_VALUE,
                response);
        controller.chat(
                "session-handoff",
                Map.of("message", "转客服"),
                MediaType.APPLICATION_JSON_VALUE,
                response);
        controller.chat(
                "session-other",
                Map.of("message", "人工客服"),
                MediaType.APPLICATION_JSON_VALUE,
                response);
        controller.chat(
                "session-other",
                Map.of("message", "请转人工客服，也转客服"),
                MediaType.APPLICATION_JSON_VALUE,
                response);

        for (String english : List.of("human agent", "customer service", "human agent and customer service",
                "Please connect me to a live agent.",
                "Please don't connect me to a live agent. Continue my transfer.",
                "What are your human support hours?")) {
            when(domainRouter.route(eq("session-handoff"), eq(english), ArgumentMatchers.<Set<String>>any()))
                    .thenReturn(new DomainRouter.DomainResult("CHAT", null, "test"));
            controller.chat("session-handoff", Map.of("message", english), MediaType.APPLICATION_JSON_VALUE, response);
        }

        verify(metricsRegistry, times(8)).recordCatalogCounter(
                eq("BUS-001"), eq(1.0), eq("handoff_reason"), eq("keyword"), eq("channel"), eq("app"));
    }

    @Test
    void explicitFallbackFromChatIsNotOverwrittenAsChitchat() {
        DomainHandler handler = mock(DomainHandler.class);
        when(domainRouter.route(eq("session-1"), eq("hello"), ArgumentMatchers.<Set<String>>any()))
                .thenReturn(new DomainRouter.DomainResult("CHAT", null, "test"));
        when(domainServiceRegistry.getHandler("CHAT")).thenReturn(handler);
        when(handler.handle("session-1", "hello"))
                .thenReturn(Flux.just(StreamChunk.complete("CHAT", "能力未接入")
                        .withOutcome("fallback")));
        when(sseAdapter.toJson(any())).thenAnswer(invocation -> {
            Flux<StreamChunk> pipeline = invocation.getArgument(0);
            return pipeline.filter(StreamChunk::isTerminal).last().block();
        });

        Object output = controller.chat(
                "session-1", Map.of("message", "hello"),
                MediaType.APPLICATION_JSON_VALUE, new MockHttpServletResponse());

        assertThat(output).isInstanceOf(StreamChunk.class);
        assertThat(((StreamChunk) output).getOutcome()).isEqualTo("fallback");
    }

    @Test
    void nonChatErrorIsClassifiedAsErrorInsteadOfCompleted() {
        DomainHandler handler = mock(DomainHandler.class);
        when(domainRouter.route(eq("session-1"), eq("transfer"), ArgumentMatchers.<Set<String>>any()))
                .thenReturn(new DomainRouter.DomainResult("TRANSFER", null, "test"));
        when(domainServiceRegistry.getHandler("TRANSFER")).thenReturn(handler);
        when(handler.handle("session-1", "transfer"))
                .thenReturn(Flux.just(StreamChunk.error("业务执行失败")));
        when(sseAdapter.toJson(any())).thenAnswer(invocation -> {
            Flux<StreamChunk> pipeline = invocation.getArgument(0);
            return pipeline.filter(StreamChunk::isTerminal).last().block();
        });

        Object output = controller.chat(
                "session-1", Map.of("message", "transfer"),
                MediaType.APPLICATION_JSON_VALUE, new MockHttpServletResponse());

        assertThat(output).isInstanceOf(StreamChunk.class);
        assertThat(((StreamChunk) output).getOutcome()).isEqualTo("error");
    }

    @Test
    void forcedErrorUsesExplicitEnglishLocaleWithoutChangingErrorSemantics() {
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "forceErrorToken", "__locale_error__");
        when(sseAdapter.toJson(any())).thenAnswer(invocation -> {
            Flux<StreamChunk> pipeline = invocation.getArgument(0);
            return pipeline.filter(StreamChunk::isTerminal).last().map(StreamChunk::toWorkflowOutput).block();
        });
        Object output = controller.chat("session-en-error",
                Map.of("message", "__locale_error__", "locale", "en-US"),
                MediaType.APPLICATION_JSON_VALUE, "zh-CN", new MockHttpServletResponse());
        assertThat(output.toString()).contains("Chat is temporarily unavailable").doesNotContain("聊天服务");
        verifyNoInteractions(domainRouter);
    }
}
