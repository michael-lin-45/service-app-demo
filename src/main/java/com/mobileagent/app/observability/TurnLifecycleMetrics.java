package com.mobileagent.app.observability;

import com.mobileagent.app.data.StreamChunk;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Records one server-side turn lifecycle for both JSON and SSE consumers.
 *
 * <p>The wrapper is deliberately transport-neutral: each subscription opens one
 * active turn and closes it exactly once on completion, error, or cancellation.
 * Client E2E timing (RUN-001) and authoritative business/Skill facts do not
 * belong here.</p>
 */
@Component
public class TurnLifecycleMetrics {

    private final MetricsRegistry metricsRegistry;
    private final LongSupplier currentTimeMillis;
    private final AtomicLong activeTurns = new AtomicLong();

    @Autowired
    public TurnLifecycleMetrics(MetricsRegistry metricsRegistry) {
        this(metricsRegistry, System::currentTimeMillis);
    }

    TurnLifecycleMetrics(MetricsRegistry metricsRegistry, LongSupplier currentTimeMillis) {
        this.metricsRegistry = Objects.requireNonNull(metricsRegistry, "metricsRegistry");
        this.currentTimeMillis = Objects.requireNonNull(currentTimeMillis, "currentTimeMillis");
    }

    public Flux<StreamChunk> instrument(String sessionId, Flux<StreamChunk> source) {
        Objects.requireNonNull(source, "source");
        return Flux.defer(() -> {
            long startedAt = currentTimeMillis.getAsLong();
            AtomicBoolean firstVisibleRecorded = new AtomicBoolean();
            AtomicBoolean logicalErrorObserved = new AtomicBoolean();
            AtomicBoolean closed = new AtomicBoolean();

            long active = activeTurns.incrementAndGet();
            metricsRegistry.setCatalogGauge("RUN-017", active);

            return source
                    .doOnNext(chunk -> {
                        if (chunk != null && chunk.getType() == com.mobileagent.app.data.ChunkType.ERROR) {
                            logicalErrorObserved.set(true);
                        }
                        recordFirstVisible(startedAt, firstVisibleRecorded, chunk);
                    })
                    .doFinally(signal -> closeTurn(
                            startedAt, closed, logicalErrorObserved.get(), signal));
        });
    }

    private void recordFirstVisible(long startedAt,
                                    AtomicBoolean recorded,
                                    StreamChunk chunk) {
        if (!isUserVisible(chunk) || !recorded.compareAndSet(false, true)) {
            return;
        }
        metricsRegistry.recordCatalogDuration(
                "RUN-003", elapsedSince(startedAt));
    }

    private void closeTurn(long startedAt,
                           AtomicBoolean closed,
                           boolean logicalErrorObserved,
                           SignalType signal) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }

        long active = activeTurns.updateAndGet(value -> Math.max(0, value - 1));
        metricsRegistry.setCatalogGauge("RUN-017", active);

        long elapsed = elapsedSince(startedAt);
        metricsRegistry.recordCatalogDuration(
                "RUN-002", elapsed, "result", result(logicalErrorObserved, signal));
        metricsRegistry.recordCatalogDuration("RUN-025", elapsed);
    }

    private long elapsedSince(long startedAt) {
        return Math.max(0, currentTimeMillis.getAsLong() - startedAt);
    }

    private static boolean isUserVisible(StreamChunk chunk) {
        if (chunk == null || chunk.getType() == null) {
            return false;
        }
        return switch (chunk.getType()) {
            case CHUNK, COMPLETE -> hasText(chunk.getContent());
            case INTERRUPTED, DISAMBIGUATION -> hasText(chunk.getQuestion());
            case ERROR -> hasText(chunk.getErrorMessage());
            case THINK, REROUTE -> false;
        };
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String result(boolean logicalErrorObserved, SignalType signal) {
        if (logicalErrorObserved) {
            return "error";
        }
        if (signal == SignalType.ON_COMPLETE) {
            return "completed";
        }
        if (signal == SignalType.CANCEL) {
            return "cancelled";
        }
        return "error";
    }
}
