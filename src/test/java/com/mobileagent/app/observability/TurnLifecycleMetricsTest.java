package com.mobileagent.app.observability;

import com.mobileagent.app.data.StreamChunk;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.mobileagent.app.observability.metrics.MetricRecorder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.assertj.core.api.Assertions.assertThat;

class TurnLifecycleMetricsTest {

    private MetricsRegistry metricsRegistry;

    @BeforeEach
    void setUp() {
        metricsRegistry = mock(MetricsRegistry.class);
    }

    @Test
    void recordsFirstVisibleAndClosesCompletedTurnExactlyOnce() {
        TurnLifecycleMetrics lifecycle = new TurnLifecycleMetrics(
                metricsRegistry,
                clock(100, 140, 250));

        Flux<StreamChunk> instrumented = lifecycle.instrument("session-1", Flux.just(
                StreamChunk.think("WEALTH", "正在分析"),
                StreamChunk.chunk("WEALTH", "可见答案"),
                StreamChunk.streamingDone("WEALTH")), TurnLifecycleMetrics.Transport.SSE);

        StepVerifier.create(instrumented)
                .expectNextCount(3)
                .verifyComplete();

        InOrder gaugeOrder = inOrder(metricsRegistry);
        gaugeOrder.verify(metricsRegistry).setCatalogGauge("RUN-017", 1);
        gaugeOrder.verify(metricsRegistry).setCatalogGauge("RUN-017", 0);
        verify(metricsRegistry).recordCatalogDuration("RUN-003", 40);
        verify(metricsRegistry).recordCatalogDuration(
                "RUN-002", 150, "result", "completed");
        verify(metricsRegistry, times(1)).recordRequestOutcome("success");
        verify(metricsRegistry, never()).recordCatalogDuration(eq("RUN-025"), anyLong());
        verify(metricsRegistry, never()).recordCatalogDuration(eq("RUN-001"), anyLong());
        verify(metricsRegistry, never()).recordCatalogCounter(eq("BUS-002"), anyDouble());
        verify(metricsRegistry, never()).recordCatalogCounter(eq("AGT-016"), anyDouble());
        verify(metricsRegistry, never()).recordCatalogDuration(eq("AGT-017"), anyLong());
    }

    @Test
    void closesErroredTurnAndRestoresGauge() {
        TurnLifecycleMetrics lifecycle = new TurnLifecycleMetrics(
                metricsRegistry,
                clock(1_000, 1_030, 1_100));

        Flux<StreamChunk> source = Flux.concat(
                Flux.just(StreamChunk.chunk("CHAT", "部分内容")),
                Flux.error(new IllegalStateException("unsafe detail")));

        StepVerifier.create(lifecycle.instrument("session-2", source))
                .expectNextCount(1)
                .expectError(IllegalStateException.class)
                .verify();

        verify(metricsRegistry).setCatalogGauge("RUN-017", 1);
        verify(metricsRegistry).setCatalogGauge("RUN-017", 0);
        verify(metricsRegistry).recordCatalogDuration("RUN-003", 30);
        verify(metricsRegistry).recordCatalogDuration(
                "RUN-002", 100, "result", "error");
        verify(metricsRegistry, times(1)).recordRequestOutcome("error");
        verify(metricsRegistry, never()).recordCatalogDuration(eq("RUN-025"), anyLong());
    }

    @Test
    void terminalErrorChunkIsClassifiedAsAnErroredTurn() {
        TurnLifecycleMetrics lifecycle = new TurnLifecycleMetrics(
                metricsRegistry,
                clock(5_000, 5_040, 5_100));

        StepVerifier.create(lifecycle.instrument(
                        "session-logical-error",
                        Flux.just(StreamChunk.error("safe user-facing error")),
                        TurnLifecycleMetrics.Transport.SSE))
                .expectNextCount(1)
                .verifyComplete();

        verify(metricsRegistry).recordCatalogDuration("RUN-003", 40);
        verify(metricsRegistry).recordCatalogDuration(
                "RUN-002", 100, "result", "error");
        verify(metricsRegistry, times(1)).recordRequestOutcome("error");
        verify(metricsRegistry, never()).recordCatalogDuration(eq("RUN-025"), anyLong());
    }

    @Test
    void closesCancelledTurnAndRestoresGauge() {
        TurnLifecycleMetrics lifecycle = new TurnLifecycleMetrics(
                metricsRegistry,
                clock(2_000, 2_075));

        StepVerifier.create(lifecycle.instrument("session-3", Flux.never(), TurnLifecycleMetrics.Transport.SSE))
                .thenCancel()
                .verify();

        verify(metricsRegistry).setCatalogGauge("RUN-017", 1);
        verify(metricsRegistry).setCatalogGauge("RUN-017", 0);
        verify(metricsRegistry).recordCatalogDuration(
                "RUN-002", 75, "result", "cancelled");
        verify(metricsRegistry, times(1)).recordRequestOutcome("cancelled");
        verify(metricsRegistry, never()).recordCatalogDuration(eq("RUN-025"), anyLong());
        verify(metricsRegistry, never()).recordCatalogDuration(eq("RUN-003"), anyLong());
    }

    @Test
    void ignoresThinkingAndRerouteSignalsForFirstVisibleTiming() {
        TurnLifecycleMetrics lifecycle = new TurnLifecycleMetrics(
                metricsRegistry,
                clock(10, 80));

        StepVerifier.create(lifecycle.instrument("session-4", Flux.just(
                        StreamChunk.think("CHAT", "内部思考"),
                        StreamChunk.thinkingDone("CHAT"),
                        StreamChunk.reroute("WEALTH", "内部信号")), TurnLifecycleMetrics.Transport.SSE))
                .expectNextCount(3)
                .verifyComplete();

        verify(metricsRegistry, never()).recordCatalogDuration(eq("RUN-003"), anyLong());
        verify(metricsRegistry, times(1)).recordCatalogDuration(
                "RUN-002", 70, "result", "completed");
    }

    @Test
    void jsonRecordsRun003AtFluxCompleteNotFirstChunk() {
        TurnLifecycleMetrics lifecycle = new TurnLifecycleMetrics(
                metricsRegistry,
                clock(100, 250));

        StepVerifier.create(lifecycle.instrument("session-json", Flux.just(
                        StreamChunk.chunk("CHAT", "可见答案"),
                        StreamChunk.complete("CHAT", "全文")),
                TurnLifecycleMetrics.Transport.JSON))
                .expectNextCount(2)
                .verifyComplete();

        verify(metricsRegistry).recordCatalogDuration("RUN-003", 150);
        verify(metricsRegistry).recordCatalogDuration(
                "RUN-002", 150, "result", "completed");
        verify(metricsRegistry, never()).recordCatalogDuration("RUN-003", 40);
    }

    @Test
    void springCanConstructTheRuntimeComponent() {
        new ApplicationContextRunner()
                .withUserConfiguration(TurnLifecycleConfiguration.class)
                .withBean(MetricsRegistry.class, () -> metricsRegistry)
                .run(context -> org.assertj.core.api.Assertions.assertThat(context)
                        .hasSingleBean(TurnLifecycleMetrics.class));
    }

    @Test
    void emitsCanonicalRequestCounterAtTerminal() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MetricsRegistry metrics = new MetricsRegistry(registry, mock(MetricRecorder.class));
        TurnLifecycleMetrics lifecycle = new TurnLifecycleMetrics(metrics, clock(1, 2, 3));
        StepVerifier.create(lifecycle.instrument("s", Flux.just(StreamChunk.error("error"))))
                .expectNextCount(1).verifyComplete();
        assertThat(registry.get("ai.request.outcome.total").tag("outcome", "error")
                .counter().count()).isEqualTo(1);
        assertThat(registry.find("ai.request.outcome.total").tag("outcome", "success")
                .counter()).isNull();
    }

    @Test
    void classifiesFallbackAndTimeoutWithoutCountingSuccess() {
        TurnLifecycleMetrics lifecycle = new TurnLifecycleMetrics(metricsRegistry, clock(1, 2, 3));
        StepVerifier.create(lifecycle.instrument("fallback", Flux.just(
                StreamChunk.complete("CHAT", "fallback").withOutcome("fallback", "DEPENDENCY_UNAVAILABLE"))))
                .expectNextCount(1).verifyComplete();
        StepVerifier.create(lifecycle.instrument("timeout", Flux.just(
                StreamChunk.error("timeout").withOutcome("error", "TIMEOUT"))))
                .expectNextCount(1).verifyComplete();
        verify(metricsRegistry).recordRequestOutcome("fallback");
        verify(metricsRegistry).recordRequestOutcome("timeout");
        verify(metricsRegistry, never()).recordRequestOutcome("success");
    }

    @Configuration(proxyBeanMethods = false)
    @Import(TurnLifecycleMetrics.class)
    static class TurnLifecycleConfiguration {
    }

    private static LongSupplier clock(long... readings) {
        AtomicInteger index = new AtomicInteger();
        return () -> readings[Math.min(index.getAndIncrement(), readings.length - 1)];
    }
}
