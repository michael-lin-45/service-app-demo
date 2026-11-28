package com.bankdemo.jiuwen.workflow;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.metrics.ObservableLongGauge;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Shared OTLP metric instruments for workflow-bank runtime lifecycle events that feed
 * Prometheus recording rules and catalog metrics (REL-016/001/005/RUN-024, AGT-001/002,
 * USG-003, RUN-017, BUS-001, REL-018, RUN-008, QLT-011).
 */
final class WorkflowLifecycleMeters implements AutoCloseable {
    static final String REL_016_METRIC = "ai.agent.http.request.count";
    static final String AGT_001_METRIC = "ai.agent.run.count";
    static final String USG_003_METRIC = "ai.agent.question.total.count";
    static final String RUN_017_METRIC = "ai.agent.run.concurrency";
    static final String BUS_001_METRIC = "ai.agent.handoff.user.initiated.count";
    static final String LLM_CALL_STARTED_METRIC = "llm.call.started";
    static final String LLM_CALL_FAILED_METRIC = "llm.call.failed";
    static final String RUN_008_METRIC = "ai.agent.rag.retrieval.total.duration";
    static final String RAG_HIT_RATE_METRIC = "deepflux.rag.retrieval.hit_rate";

    static final String SHARED_RAG_COLLECTION = "demo-product-catalog-v1";
    static final String SHARED_RAG_RETRIEVER = "shared_product_knowledge";

    private static final List<Double> TIMER_BUCKETS_MS = List.of(
            5d, 10d, 25d, 50d, 100d, 200d, 500d, 1000d, 2000d, 5000d, 10000d, 30000d, 60000d);
    private static final List<Double> RATIO_BUCKETS = List.of(0.5d);

    private static final AttributeKey<String> AI_METRIC_ID = AttributeKey.stringKey("ai.metric.id");
    private static final AttributeKey<String> AI_METRIC_KIND = AttributeKey.stringKey("ai.metric.kind");
    private static final AttributeKey<String> ENDPOINT = AttributeKey.stringKey("endpoint");
    private static final AttributeKey<String> MODALITY = AttributeKey.stringKey("modality");
    private static final AttributeKey<String> CHANNEL = AttributeKey.stringKey("channel");
    private static final AttributeKey<String> HANDOFF_REASON = AttributeKey.stringKey("handoff_reason");
    private static final AttributeKey<String> MODEL = AttributeKey.stringKey("model");
    private static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error_type");
    private static final AttributeKey<String> TOP_K = AttributeKey.stringKey("top_k");
    private static final AttributeKey<String> CANDIDATE_COUNT = AttributeKey.stringKey("candidate_count");
    private static final AttributeKey<String> COLLECTION = AttributeKey.stringKey("collection");
    private static final AttributeKey<String> RETRIEVER = AttributeKey.stringKey("retriever");

    private static final Attributes REL_016_ATTRS = Attributes.of(
            AI_METRIC_ID, "REL-016",
            AI_METRIC_KIND, "counter",
            ENDPOINT, WorkflowServerTurnMetricsOwner.ENDPOINT);
    private static final Attributes AGT_001_ATTRS = Attributes.of(
            AI_METRIC_ID, "AGT-001",
            AI_METRIC_KIND, "counter");
    private static final Attributes USG_003_ATTRS = Attributes.of(
            AI_METRIC_ID, "USG-003",
            AI_METRIC_KIND, "counter",
            MODALITY, "text",
            CHANNEL, "app");
    private static final Attributes RUN_017_ATTRS = Attributes.of(
            AI_METRIC_ID, "RUN-017",
            AI_METRIC_KIND, "gauge");
    private static final Attributes BUS_001_ATTRS = Attributes.of(
            AI_METRIC_ID, "BUS-001",
            AI_METRIC_KIND, "counter",
            HANDOFF_REASON, "keyword",
            CHANNEL, "app");
    private static final Attributes RAG_HIT_RATE_ATTRS = Attributes.of(
            COLLECTION, SHARED_RAG_COLLECTION,
            RETRIEVER, SHARED_RAG_RETRIEVER);

    static final WorkflowLifecycleMeters NOOP = new WorkflowLifecycleMeters(null, () -> false);
    private static final AtomicReference<WorkflowLifecycleMeters> ACTIVE = new AtomicReference<>();

    private final Meter meter;
    private final BooleanSupplier recordingEnabled;
    private final LongCounter rel016RequestCount;
    private final LongCounter agt001RunCount;
    private final LongCounter usg003QuestionCount;
    private final LongCounter bus001HandoffCount;
    private final LongCounter llmCallStarted;
    private final LongCounter llmCallFailed;
    private final DoubleHistogram ragRetrievalDuration;
    private final DoubleHistogram ragRetrievalHitRate;

    private final AtomicLong activeTurns = new AtomicLong();
    private final AtomicLong peakTurns = new AtomicLong();
    private final Object gaugeLock = new Object();
    private final ConcurrentHashMap<String, Attributes> modelAttrsCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Attributes> ragDurationAttrsCache = new ConcurrentHashMap<>();
    private ObservableLongGauge runConcurrencyGauge;
    private volatile boolean closed;

    private WorkflowLifecycleMeters(Meter meter, BooleanSupplier recordingEnabled) {
        this.meter = meter;
        this.recordingEnabled = recordingEnabled == null ? () -> true : recordingEnabled;
        if (meter == null) {
            this.rel016RequestCount = null;
            this.agt001RunCount = null;
            this.usg003QuestionCount = null;
            this.bus001HandoffCount = null;
            this.llmCallStarted = null;
            this.llmCallFailed = null;
            this.ragRetrievalDuration = null;
            this.ragRetrievalHitRate = null;
            return;
        }
        this.rel016RequestCount = meter.counterBuilder(REL_016_METRIC)
                .setUnit("1")
                .setDescription("Accepted workflow-bank chat request count")
                .build();
        this.agt001RunCount = meter.counterBuilder(AGT_001_METRIC)
                .setUnit("1")
                .setDescription("Workflow-bank agent run start count")
                .build();
        this.usg003QuestionCount = meter.counterBuilder(USG_003_METRIC)
                .setUnit("1")
                .setDescription("Workflow-bank user question count")
                .build();
        this.bus001HandoffCount = meter.counterBuilder(BUS_001_METRIC)
                .setUnit("1")
                .setDescription("User-initiated keyword handoff count")
                .build();
        this.llmCallStarted = meter.counterBuilder(LLM_CALL_STARTED_METRIC)
                .setUnit("1")
                .setDescription("Raw LLM call started count")
                .build();
        this.llmCallFailed = meter.counterBuilder(LLM_CALL_FAILED_METRIC)
                .setUnit("1")
                .setDescription("Raw LLM call failed count")
                .build();
        this.ragRetrievalDuration = meter.histogramBuilder(RUN_008_METRIC)
                .setUnit("ms")
                .setDescription("Shared RAG retrieval end-to-end duration")
                .setExplicitBucketBoundariesAdvice(TIMER_BUCKETS_MS)
                .build();
        this.ragRetrievalHitRate = meter.histogramBuilder(RAG_HIT_RATE_METRIC)
                .setUnit("1")
                .setDescription("Binary shared RAG retrieval hit indicator")
                .setExplicitBucketBoundariesAdvice(RATIO_BUCKETS)
                .build();
    }

    static WorkflowLifecycleMeters create(Meter meter, BooleanSupplier recordingEnabled) {
        return new WorkflowLifecycleMeters(Objects.requireNonNull(meter, "meter"), recordingEnabled);
    }

    static WorkflowLifecycleMeters bindActive(WorkflowLifecycleMeters meters) {
        if (meters != null && meters.meter != null) {
            ACTIVE.set(meters);
        }
        return meters;
    }

    static WorkflowLifecycleMeters activeOrNoop() {
        WorkflowLifecycleMeters active = ACTIVE.get();
        return active == null || active.closed ? NOOP : active;
    }

    void recordTurnAdmitted(boolean handoffKeyword) {
        if (!isActive()) {
            return;
        }
        ensureConcurrencyGaugeRegistered();
        long current = activeTurns.incrementAndGet();
        peakTurns.accumulateAndGet(current, Math::max);
        rel016RequestCount.add(1L, REL_016_ATTRS);
        agt001RunCount.add(1L, AGT_001_ATTRS);
        usg003QuestionCount.add(1L, USG_003_ATTRS);
        if (handoffKeyword) {
            bus001HandoffCount.add(1L, BUS_001_ATTRS);
        }
    }

    void recordTurnEnded() {
        if (meter == null || closed) {
            return;
        }
        activeTurns.updateAndGet(v -> Math.max(0L, v - 1L));
    }

    void recordLlmCallStarted(String modelName) {
        if (!isActive()) {
            return;
        }
        String normalizedModel = normalizeText(modelName, "unknown");
        Attributes attrs = modelAttrsCache.computeIfAbsent(normalizedModel, m -> Attributes.of(MODEL, m));
        llmCallStarted.add(1L, attrs);
    }

    void recordLlmCallFailed(String modelName, String errorType) {
        if (!isActive()) {
            return;
        }
        String normalizedModel = normalizeText(modelName, "unknown");
        String normalizedErrorType = normalizeText(errorType, "error");
        llmCallFailed.add(1L, Attributes.of(MODEL, normalizedModel, ERROR_TYPE, normalizedErrorType));
    }

    void recordRagLookup(long elapsedNanos, String retrievalOutcome, int candidateCount) {
        if (!isActive()) {
            return;
        }
        String normalizedCount = Integer.toString(Math.max(0, candidateCount));
        Attributes durationAttrs = ragDurationAttrsCache.computeIfAbsent(normalizedCount, count -> Attributes.of(
                AI_METRIC_ID, "RUN-008",
                AI_METRIC_KIND, "timer",
                TOP_K, "1",
                CANDIDATE_COUNT, count));
        double elapsedMs = Math.max(0d, elapsedNanos / 1_000_000d);
        ragRetrievalDuration.record(elapsedMs, durationAttrs);
        double hit = "HIT".equals(retrievalOutcome) ? 1.0d : 0.0d;
        ragRetrievalHitRate.record(hit, RAG_HIT_RATE_ATTRS);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        ACTIVE.compareAndSet(this, null);
        ObservableLongGauge gauge;
        synchronized (gaugeLock) {
            gauge = this.runConcurrencyGauge;
            this.runConcurrencyGauge = null;
        }
        if (gauge != null) {
            try {
                gauge.close();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private boolean isActive() {
        return meter != null && !closed && recordingEnabled.getAsBoolean();
    }

    private void ensureConcurrencyGaugeRegistered() {
        if (runConcurrencyGauge != null || closed || meter == null) {
            return;
        }
        synchronized (gaugeLock) {
            if (runConcurrencyGauge != null || closed) {
                return;
            }
            runConcurrencyGauge = meter.gaugeBuilder(RUN_017_METRIC)
                    .ofLongs()
                    .setUnit("1")
                    .setDescription("Peak active workflow-bank turns per scrape interval")
                    .buildWithCallback(measurement -> {
                        if (closed) {
                            return;
                        }
                        long current = Math.max(0L, activeTurns.get());
                        long peak = peakTurns.getAndSet(current);
                        measurement.record(Math.max(current, peak), RUN_017_ATTRS);
                    });
        }
    }

    private static String normalizeText(String value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? fallback : trimmed;
    }
}
