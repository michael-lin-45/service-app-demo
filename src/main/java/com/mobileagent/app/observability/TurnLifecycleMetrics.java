package com.mobileagent.app.observability;

import com.mobileagent.app.data.StreamChunk;
import com.mobilebank.cohort.NativeTurnRoster;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Records one server-side turn lifecycle for both JSON and SSE consumers.
 *
 * <p>RUN-003 (E2E first visible) is transport-aware: SSE records at the first
 * user-visible chunk; JSON records when the flux completes (full response).
 * The timestamp is written onto the L0 envelope span, not the current LLM span.</p>
 */
@Component
public class TurnLifecycleMetrics {

    public enum Transport {
        SSE,
        JSON
    }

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
        return instrument(sessionId, source, Transport.SSE);
    }

    public Flux<StreamChunk> instrument(String sessionId, Flux<StreamChunk> source, Transport transport) {
        return instrument(sessionId, source, transport, NativeTurnRoster.DISABLED);
    }

    public Flux<StreamChunk> instrument(String sessionId, Flux<StreamChunk> source, Transport transport,
            NativeTurnRoster.Ticket admitted) {
        Objects.requireNonNull(source, "source");
        Transport mode = transport == null ? Transport.SSE : transport;
        return Flux.defer(() -> {
            long startedAt = currentTimeMillis.getAsLong();
            AtomicBoolean firstVisibleRecorded = new AtomicBoolean();
            AtomicBoolean logicalErrorObserved = new AtomicBoolean();
            AtomicReference<String> explicitOutcome = new AtomicReference<>();
            AtomicBoolean closed = new AtomicBoolean();

            long active = activeTurns.incrementAndGet();
            metricsRegistry.setCatalogGauge("RUN-017", active);

            return source
                    .doOnNext(chunk -> {
                        if (chunk != null && chunk.getType() == com.mobileagent.app.data.ChunkType.ERROR) {
                            logicalErrorObserved.set(true);
                            explicitOutcome.set("TIMEOUT".equals(chunk.getOutcomeReason()) ? "timeout" : "error");
                        } else if (chunk != null && "fallback".equals(chunk.getOutcome())) {
                            explicitOutcome.compareAndSet(null, "fallback");
                        }
                        if (mode == Transport.SSE) {
                            recordFirstVisible(startedAt, firstVisibleRecorded, chunk);
                        }
                    })
                    .doFinally(signal -> {
                        boolean logicalError = logicalErrorObserved.get();
                        admitted.finish(switch (result(logicalError, signal)) {
                            case "completed" -> NativeTurnRoster.Outcome.SUCCESS;
                            case "cancelled" -> NativeTurnRoster.Outcome.CANCELLED;
                            default -> NativeTurnRoster.Outcome.FAILURE;
                        });
                        closeTurn(startedAt, closed, firstVisibleRecorded, logicalError, explicitOutcome.get(), signal, mode);
                    });
        });
    }

    private void recordFirstVisible(long startedAt,
                                    AtomicBoolean recorded,
                                    StreamChunk chunk) {
        if (!isUserVisible(chunk) || !recorded.compareAndSet(false, true)) {
            return;
        }
        long now = currentTimeMillis.getAsLong();
        metricsRegistry.recordCatalogDuration("RUN-003", Math.max(0, now - startedAt));
        AgentSpanContext.recordE2eFirstVisible(now);
    }

    private void closeTurn(long startedAt,
                           AtomicBoolean closed,
                           AtomicBoolean firstVisibleRecorded,
                           boolean logicalErrorObserved,
                           String explicitOutcome,
                           SignalType signal,
                           Transport mode) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }

        long active = activeTurns.updateAndGet(value -> Math.max(0, value - 1));
        metricsRegistry.setCatalogGauge("RUN-017", active);

        long elapsed = elapsedSince(startedAt);
        if (mode == Transport.JSON
                && signal != SignalType.CANCEL
                && firstVisibleRecorded.compareAndSet(false, true)) {
            metricsRegistry.recordCatalogDuration("RUN-003", elapsed);
            AgentSpanContext.recordE2eFirstVisible(startedAt + elapsed);
        }
        String result = result(logicalErrorObserved, signal);
        metricsRegistry.recordCatalogDuration("RUN-002", elapsed, "result", result);
        try {
            String outcome = signal == SignalType.CANCEL ? "cancelled"
                    : logicalErrorObserved ? explicitOutcome
                    : signal != SignalType.ON_COMPLETE ? "error"
                    : explicitOutcome != null ? explicitOutcome : "success";
            metricsRegistry.recordRequestOutcome(outcome);
        } catch (RuntimeException unavailableMetric) {
            // Telemetry must not change the outcome of the business stream.
        }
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
