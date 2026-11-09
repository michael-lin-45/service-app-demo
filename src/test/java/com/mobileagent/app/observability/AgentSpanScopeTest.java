package com.mobileagent.app.observability;

import com.mobileagent.app.data.StreamChunk;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class AgentSpanScopeTest {

    @Test void synchronousSupplierFailureAlwaysReleasesTheTurnAndEnvelope() {
        var frozen = new com.mobileagent.app.i18n.TurnContext.Frozen("supplier-fail", "en-US", null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> AgentSpanScope.wrapL0("scope-fail", null, "hello", frozen,
                () -> { throw new IllegalStateException("construction failed"); }).blockLast())
                .isInstanceOf(IllegalStateException.class);
        assertThat(AgentSpanContext.get()).isNull();
        assertThat(com.mobileagent.app.i18n.TurnContext.get("supplier-fail")).isNull();
    }

    private InMemorySpanExporter exporter;
    private OpenTelemetrySdk sdk;

    @BeforeEach
    void setUp() {
        GlobalOpenTelemetry.resetForTest();
        exporter = InMemorySpanExporter.create();
        SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        sdk = OpenTelemetrySdk.builder().setTracerProvider(tracerProvider).buildAndRegisterGlobal();
    }

    @AfterEach
    void clear() {
        AgentSpanContext.clear();
        if (sdk != null) {
            sdk.close();
        }
        GlobalOpenTelemetry.resetForTest();
    }

    @Test
    void clearsThreadLocalAfterSequenceCompletes() {
        AtomicBoolean seenInside = new AtomicBoolean();
        Flux.just(StreamChunk.complete("CHAT", "ok"))
                .transform(inner -> AgentSpanScope.wrapL0("s1", "u1", "hello", () -> inner.doOnNext(v -> {
                    seenInside.set(AgentSpanContext.get() != null);
                    assertThat(AgentSpanContext.get().getAgentName()).isEqualTo("DomainRouter");
                    assertThat(AgentSpanContext.get().getAgentLayer()).isEqualTo("L0");
                })))
                .blockLast();
        assertThat(seenInside.get()).isTrue();
        assertThat(AgentSpanContext.get()).isNull();
    }

    @Test
    void finishEnvelopeEndsCapturedSpanWhenCalledFromAnotherThread() throws Exception {
        AgentSpanContext ctx = AgentSpanContext.openRouterSpan("L0", "DomainRouter", "s1", "u1", "hello");
        io.opentelemetry.api.trace.Span span = AgentSpanContext.envelopeSpan();
        assertThat(span).isNotNull();
        assertThat(span.isRecording()).isTrue();

        CountDownLatch latch = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            AgentSpanContext.finishEnvelope(ctx, "ok");
            latch.countDown();
        }, "wrapL0-offthread");
        worker.start();
        assertThat(latch.await(2, TimeUnit.SECONDS)).isTrue();
        worker.join(2_000);
        assertThat(span.isRecording()).isFalse();
        AgentSpanContext.clear();
        assertThat(AgentSpanContext.get()).isNull();
    }

    @Test
    void wrapL0EndsAtCommitNotWhenFluxCompletes() {
        reactor.core.publisher.Sinks.Many<StreamChunk> sink =
                reactor.core.publisher.Sinks.many().unicast().onBackpressureBuffer();
        AgentSpanScope.wrapL0("s1", "u1", "hello", () -> {
                    AgentSpanContext ctx = AgentSpanContext.get();
                    assertThat(ctx).isNotNull();
                    ctx.commitIntent("CHAT", java.util.Map.of("routing.mode", "deterministic"));
                    assertThat(AgentSpanContext.get()).isNull();
                    return sink.asFlux();
                })
                .subscribe();
        assertThat(exporter.getFinishedSpanItems())
                .extracting(io.opentelemetry.sdk.trace.data.SpanData::getName)
                .contains("L0-DomainRouter");
        sink.tryEmitNext(StreamChunk.complete("CHAT", "ok"));
        sink.tryEmitComplete();
        assertThat(exporter.getFinishedSpanItems().stream()
                .filter(s -> "L0-DomainRouter".equals(s.getName()))
                .count()).isEqualTo(1L);
    }

    @Test
    void wrapL0WritesE2eFirstVisibleOnCapturedHttpSpan() {
        io.opentelemetry.api.trace.Span http = GlobalOpenTelemetry.getTracer("http-test")
                .spanBuilder("HTTP POST /api/bank/chat")
                .setSpanKind(io.opentelemetry.api.trace.SpanKind.SERVER)
                .startSpan();
        try (io.opentelemetry.context.Scope ignored = http.makeCurrent()) {
            Flux.just(StreamChunk.chunk("CHAT", "首包可见"))
                    .publishOn(reactor.core.scheduler.Schedulers.boundedElastic())
                    .transform(inner -> AgentSpanScope.wrapL0("s1", "u1", "hello", () -> inner))
                    .blockLast();
        } finally {
            http.end();
        }
        io.opentelemetry.sdk.trace.data.SpanData httpData = exporter.getFinishedSpanItems().stream()
                .filter(s -> "HTTP POST /api/bank/chat".equals(s.getName()))
                .findFirst()
                .orElseThrow();
        assertThat(httpData.getAttributes().get(
                io.opentelemetry.api.common.AttributeKey.stringKey("e2e.first_visible_time")))
                .isNotBlank();
    }
}
