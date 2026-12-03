package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.NativeMeterSource;
import com.bankdemo.jiuwen.result.meter.OwnedSdkNativeMeterSource;
import com.mobileagent.app.observability.HandoffKeyword;
import com.mobilebank.cohort.NativeTurnRoster;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputExecutionIdentity;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputTurnBoundaryFactory;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.ServeInputBoundary;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import org.springframework.core.env.Environment;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * WORKFLOW_SERVER_TURN_V1: business producer start/publication/terminal, not HTTP delivery.
 * Private prototype: deliberately has no automatic Spring bean registration or exporter factory.
 */
final class WorkflowServerTurnMetricsOwner implements AutoCloseable {
    static final String SOURCE = "WORKFLOW_SERVER_TURN_V1";
    static final String ENABLED = "workflow.bank.server-turn-metrics.enabled";
    static final String DURATION = "ai.agent.turn.server.duration";
    static final String FIRST = "ai.agent.turn.first.visible.content.duration";
    static final String ENDPOINT = "/api/jiuwen/workflow-bank/chat";
    static final String SYSTEM = "mobile-bank-jiuwen-java";
    static final String PRODUCER = "mobile-bank-jiuwen-java-workflow";
    private static final List<Double> BUCKETS = List.of(5d,10d,25d,50d,100d,200d,500d,1000d,
            2000d,5000d,10000d,30000d,60000d);
    private static final Attributes FIRST_GOVERNED = Attributes.builder()
            .put("ai.metric.id", "RUN-003").put("ai.metric.kind", "timer").build();
    private static final Turn NOOP = new Turn(null, 0);
    private final NativeMeterSource source;
    private final LongSupplier nanoTime;
    private final DoubleHistogram duration;
    private final DoubleHistogram first;
    private final WorkflowLifecycleMeters lifecycleMeters;
    // SDK Boundary owns each identity. Values retain no identity/request/boundary/session IDs.
    private final WeakHashMap<InputExecutionIdentity, Turn> admitted = new WeakHashMap<>();
    private volatile boolean closed;

    private WorkflowServerTurnMetricsOwner(NativeMeterSource source, LongSupplier nanoTime) {
        this.source = source;
        this.nanoTime = nanoTime;
        if (source == null) {
            duration = null;
            first = null;
            lifecycleMeters = WorkflowLifecycleMeters.NOOP;
            return;
        }
        duration = source.meter().histogramBuilder(DURATION).setUnit("ms")
                .setDescription(SOURCE + ": admitted business producer start to terminal; excludes pre-worker queue and HTTP delivery")
                .setExplicitBucketBoundariesAdvice(BUCKETS).build();
        first = source.meter().histogramBuilder(FIRST).setUnit("ms")
                .setDescription(SOURCE + ": first Spring-visible outer business publication; not provider TTFT or client receipt")
                .setExplicitBucketBoundariesAdvice(BUCKETS).build();
        lifecycleMeters = WorkflowLifecycleMeters.create(source.meter(), () -> !closed && source.recordingEnabled());
    }

    static WorkflowServerTurnMetricsOwner disabled() { return new WorkflowServerTurnMetricsOwner(null, null); }

    static WorkflowServerTurnMetricsOwner configured(Environment env, Supplier<? extends NativeMeterSource> factory) {
        return create(Boolean.parseBoolean(env.getProperty(ENABLED, "false")), factory, System::nanoTime);
    }

    static WorkflowServerTurnMetricsOwner create(boolean enabled,
            Supplier<? extends NativeMeterSource> factory, LongSupplier nanoTime) {
        if (!enabled) return disabled(); // no source, reader, exporter, instrument or clock call
        Objects.requireNonNull(nanoTime, "nanoTime");
        NativeMeterSource source = Objects.requireNonNull(factory.get(), "source");
        try {
            if (!source.recordingEnabled()) throw new IllegalStateException("WORKFLOW_SERVER_TURN_RECORDING_REQUIRED");
            WorkflowServerTurnMetricsOwner owner = new WorkflowServerTurnMetricsOwner(source, nanoTime);
            WorkflowLifecycleMeters.bindActive(owner.lifecycleMeters);
            return owner;
        }
        catch (RuntimeException failure) {
            try { source.close(); } catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    /** Call inside the admitted worker, immediately before opening the real input boundary. */
    Pending businessStarted() {
        if (source == null || closed) return new Pending(null, 0);
        try { return new Pending(this, nanoTime.getAsLong()); }
        catch (RuntimeException unavailableClock) { return new Pending(null, 0); }
    }

    final class Pending {
        private final WorkflowServerTurnMetricsOwner owner;
        private final long started;
        private InputExecutionIdentity identity;
        private Turn turn;
        private Pending(WorkflowServerTurnMetricsOwner owner, long started) { this.owner = owner; this.started = started; }

        synchronized Turn admit(InputTurnBoundaryFactory factory, ServeRequest request, ServeInputBoundary boundary) {
            return admit(factory, request, boundary, null, null, null);
        }

        synchronized Turn admit(InputTurnBoundaryFactory factory, ServeRequest request, ServeInputBoundary boundary,
                NativeTurnRoster roster, String sessionId, String requestId) {
            if (owner == null || owner.closed) return NOOP;
            try {
                InputExecutionIdentity verified = factory.requireExecutionOf(boundary, request);
                if (!SYSTEM.equals(verified.systemKey()) || !PRODUCER.equals(verified.producer())) return NOOP;
                if (identity != null && identity != verified) return NOOP;
                if (turn != null) return turn;
                synchronized (owner.admitted) {
                    turn = owner.admitted.get(verified);
                    if (turn == null) {
                        turn = new Turn(owner, started);
                        if (roster != null) turn.admission = roster.admitted(sessionId, requestId);
                        owner.admitted.put(verified, turn);
                        owner.lifecycleMeters.recordTurnAdmitted(matchesHandoff(request));
                    }
                }
                identity = verified;
                return turn;
            } catch (RuntimeException invalidIdentity) { return NOOP; }
        }
    }

    enum Terminal { COMPLETED, ERROR, PRODUCER_CANCELLED }

    static final class Turn {
        private final WorkflowServerTurnMetricsOwner owner;
        private final long started;
        private boolean firstPublished;
        private boolean logicalError;
        private boolean ended;
        private NativeTurnRoster.Ticket admission = NativeTurnRoster.DISABLED;
        private String outcomeOverride;
        private String statusClassOverride;
        private String errorTypeOverride;
        private Turn(WorkflowServerTurnMetricsOwner owner, long started) { this.owner = owner; this.started = started; }

        /** Called before the downstream emitter, matching Spring doOnNext publication semantics. */
        synchronized void published(WorkflowTurnBusinessEvent event) {
            if (owner == null || ended || event == null) return;
            if (event.type() == WorkflowTurnBusinessEvent.Type.ERROR) logicalError = true;
            if (firstPublished || !event.visible()) return;
            firstPublished = true;
            owner.record(owner.first, started, FIRST_GOVERNED);
        }

        synchronized void logicalFailure() { if (owner != null && !ended) logicalError = true; }

        synchronized void outcome(String outcome, String statusClass, String errorType) {
            if (owner == null || ended) return;
            this.outcomeOverride = outcome;
            this.statusClassOverride = statusClass;
            this.errorTypeOverride = errorType;
        }

        /** Only producer terminal signals; never synthesize PRODUCER_CANCELLED from an IOException. */
        synchronized void terminal(Terminal signal) {
            if (owner == null || ended || signal == null) return;
            ended = true;
            owner.lifecycleMeters.recordTurnEnded();
            String resolvedOutcome = outcomeOverride;
            String resolvedStatusClass = statusClassOverride;
            String resolvedErrorType = errorTypeOverride;
            if (resolvedOutcome == null || (logicalError && "success".equals(resolvedOutcome))) {
                resolvedOutcome = logicalError || signal == Terminal.ERROR ? "error"
                        : signal == Terminal.PRODUCER_CANCELLED ? "cancelled" : "success";
                resolvedStatusClass = "success".equals(resolvedOutcome) ? "2xx" : "5xx";
                resolvedErrorType = "success".equals(resolvedOutcome) ? "none"
                        : "cancelled".equals(resolvedOutcome) ? "cancelled" : "turn_error";
            }
            owner.lifecycleMeters.recordRequestOutcome(resolvedOutcome, resolvedStatusClass, resolvedErrorType);
            String result = logicalError || signal == Terminal.ERROR ? "error"
                    : signal == Terminal.PRODUCER_CANCELLED ? "cancelled" : "completed";
            admission.finish(switch (result) {
                case "completed" -> NativeTurnRoster.Outcome.SUCCESS;
                case "cancelled" -> NativeTurnRoster.Outcome.CANCELLED;
                default -> NativeTurnRoster.Outcome.FAILURE;
            });
            owner.record(owner.duration, started, Attributes.builder()
                    .put("ai.metric.id", "RUN-002").put("ai.metric.kind", "timer")
                    .put("endpoint", ENDPOINT).put("result", result).build());
        }
    }

    private void record(DoubleHistogram histogram, long started, Attributes attributes) {
        if (closed) return;
        try {
            if (!source.recordingEnabled()) return;
            long elapsed = nanoTime.getAsLong() - started;
            if (elapsed >= 0) histogram.record(elapsed / 1_000_000d, attributes);
        } catch (RuntimeException unavailableMetric) { /* telemetry cannot replace the business outcome */ }
    }

    boolean enabled() { return source != null; }
    record Readiness(boolean enabled, boolean recording, boolean exporting, String state) { }
    Readiness readiness() {
        if (source == null) return new Readiness(false, false, false, "DISABLED");
        if (closed) return new Readiness(true, false, false, "CLOSED");
        try {
            boolean recording = source.recordingEnabled();
            boolean exporting = source.exporting();
            return new Readiness(true, recording, exporting,
                    !recording ? "NOT_RECORDING" : exporting ? "EXPORT_ACK_OBSERVED" : "WAITING_FIRST_EXPORT");
        } catch (RuntimeException unavailable) { return new Readiness(true, false, false, "SOURCE_UNAVAILABLE"); }
    }

    private static boolean matchesHandoff(ServeRequest request) {
        if (request == null) return false;
        String userQuery = request.lastUserQuery();
        if (userQuery != null && !userQuery.isBlank()) {
            return HandoffKeyword.matches(userQuery);
        }
        List<Map<String, Object>> messages = request.getMessages();
        if (messages != null) {
            for (int i = messages.size() - 1; i >= 0; i--) {
                Map<String, Object> message = messages.get(i);
                if (message != null && "user".equals(message.get("role"))) {
                    Object content = message.get("content");
                    if (content instanceof String text && !text.isBlank()) {
                        return HandoffKeyword.matches(text);
                    }
                }
            }
        }
        return false;
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        lifecycleMeters.close();
        if (source != null) {
            try {
                if (source instanceof OwnedSdkNativeMeterSource owned)
                    owned.forceFlush().join(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (RuntimeException unavailableFlush) { /* keep original business shutdown outcome */ }
            finally { source.close(); }
        }
    }
}
