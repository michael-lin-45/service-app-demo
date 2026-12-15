package com.bankdemo.jiuwen.workflow;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.metrics.ObservableLongGauge;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Shared OTLP metric instruments for workflow-bank runtime lifecycle events that feed
 * Prometheus recording rules and catalog metrics (REL-016/001/003/005/006/015, AGT-001/002/016-020,
 * USG-003, RUN-017, BUS-001, REL-018, RUN-006/007/008, QLT-011/024).
 */
final class WorkflowLifecycleMeters implements AutoCloseable {
    static final String REL_016_METRIC = "ai.agent.http.request.count";
    static final String AGT_001_METRIC = "ai.agent.run.count";
    static final String USG_003_METRIC = "ai.agent.question.total.count";
    static final String RUN_017_METRIC = "ai.agent.run.concurrency";
    static final String BUS_001_METRIC = "ai.agent.handoff.user.initiated.count";
    static final String LLM_CALL_STARTED_METRIC = "llm.call.started";
    static final String LLM_CALL_FAILED_METRIC = "llm.call.failed";
    static final String RUN_006_METRIC = "db.vector.client.operation";
    static final String RUN_007_METRIC = "ai.agent.rag.rerank.duration";
    static final String RUN_008_METRIC = "ai.agent.rag.retrieval.total.duration";
    static final String RAG_HIT_RATE_METRIC = "deepflux.rag.retrieval.hit_rate";
    static final String SKILL_STARTED_TOTAL_METRIC = "ai.skill.execution.started.total";
    static final String SKILL_EXECUTION_TOTAL_METRIC = "ai.skill.execution.total";
    static final String SKILL_EXECUTION_DURATION_METRIC = "ai.skill.execution.duration";
    static final String SKILL_LOAD_FAILED_TOTAL_METRIC = "ai.skill.load.failed.total";
    static final String INTENT_ROUTING_TOTAL_METRIC = "ai.intent.routing.total";
    static final String TOOL_EXECUTION_TOTAL_METRIC = "ai.tool.execution.total";
    static final String EXTERNAL_DEPENDENCY_DURATION_METRIC = "ai.external.dependency.duration";
    static final String REQUEST_OUTCOME_TOTAL_METRIC = "ai.request.outcome.total";
    static final String INTENT_CONFIDENCE_THRESHOLD_VERSION = "v1";

    static final String SHARED_RAG_COLLECTION = "demo-product-catalog-v1";
    static final String SHARED_RAG_RETRIEVER = "shared_product_knowledge";

    private static final List<Double> TIMER_BUCKETS_MS = List.of(
            5d, 10d, 25d, 50d, 100d, 200d, 500d, 1000d, 2000d, 5000d, 10000d, 30000d, 60000d);
    private static final List<Double> RATIO_BUCKETS = List.of(0.5d);
    private static final Set<String> ALLOWED_DEPENDENCIES = Set.of(
            "redis", "sqlite", "h2", "rag_vector", "llm_gateway", "bank_core");
    private static final Set<String> ALLOWED_REQUEST_OUTCOMES = Set.of(
            "success", "fallback", "rejected", "client_error", "timeout", "error", "cancelled");
    private static final Set<String> ALLOWED_STATUS_CLASSES = Set.of("2xx", "4xx", "5xx");

    private static final AttributeKey<String> AI_METRIC_ID = AttributeKey.stringKey("ai.metric.id");
    private static final AttributeKey<String> AI_METRIC_KIND = AttributeKey.stringKey("ai.metric.kind");
    private static final AttributeKey<String> ENDPOINT = AttributeKey.stringKey("endpoint");
    private static final AttributeKey<String> MODALITY = AttributeKey.stringKey("modality");
    private static final AttributeKey<String> CHANNEL = AttributeKey.stringKey("channel");
    private static final AttributeKey<String> HANDOFF_REASON = AttributeKey.stringKey("handoff_reason");
    private static final AttributeKey<String> MODEL = AttributeKey.stringKey("model");
    private static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error_type");
    private static final AttributeKey<String> VECTOR_STORE = AttributeKey.stringKey("vector_store");
    private static final AttributeKey<String> INDEX = AttributeKey.stringKey("index");
    private static final AttributeKey<String> QUERY_TYPE = AttributeKey.stringKey("query_type");
    private static final AttributeKey<String> RERANK_MODEL = AttributeKey.stringKey("rerank_model");
    private static final AttributeKey<String> TOP_K = AttributeKey.stringKey("top_k");
    private static final AttributeKey<String> CANDIDATE_COUNT = AttributeKey.stringKey("candidate_count");
    private static final AttributeKey<String> COLLECTION = AttributeKey.stringKey("collection");
    private static final AttributeKey<String> RETRIEVER = AttributeKey.stringKey("retriever");
    private static final AttributeKey<String> SYSTEM_KEY = AttributeKey.stringKey("system_key");
    private static final AttributeKey<String> SKILL_NAME = AttributeKey.stringKey("skill_name");
    private static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("outcome");
    private static final AttributeKey<String> CONFIDENCE_BUCKET = AttributeKey.stringKey("confidence_bucket");
    private static final AttributeKey<String> AMBIGUOUS = AttributeKey.stringKey("ambiguous");
    private static final AttributeKey<String> CONFIDENCE_THRESHOLD_VERSION = AttributeKey.stringKey("confidence_threshold_version");
    private static final AttributeKey<String> TOOL_NAME = AttributeKey.stringKey("tool_name");
    private static final AttributeKey<String> DEPENDENCY = AttributeKey.stringKey("dependency");
    private static final AttributeKey<String> STATUS_CLASS = AttributeKey.stringKey("status_class");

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
    private final DoubleHistogram ragVectorStage;
    private final DoubleHistogram ragRerankStage;
    private final DoubleHistogram ragRetrievalDuration;
    private final DoubleHistogram ragRetrievalHitRate;
    private final LongCounter skillStartedTotal;
    private final LongCounter skillExecutionTotal;
    private final DoubleHistogram skillExecutionDuration;
    private final LongCounter skillLoadFailedTotal;
    private final LongCounter intentRoutingTotal;
    private final LongCounter toolExecutionTotal;
    private final DoubleHistogram externalDependencyDuration;
    private final LongCounter requestOutcomeTotal;

    private final AtomicLong activeTurns = new AtomicLong();
    private final AtomicLong peakTurns = new AtomicLong();
    private final Object gaugeLock = new Object();
    private final ConcurrentHashMap<String, Attributes> modelAttrsCache = new ConcurrentHashMap<>();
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
            this.ragVectorStage = null;
            this.ragRerankStage = null;
            this.ragRetrievalDuration = null;
            this.ragRetrievalHitRate = null;
            this.skillStartedTotal = null;
            this.skillExecutionTotal = null;
            this.skillExecutionDuration = null;
            this.skillLoadFailedTotal = null;
            this.intentRoutingTotal = null;
            this.toolExecutionTotal = null;
            this.externalDependencyDuration = null;
            this.requestOutcomeTotal = null;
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
        this.ragVectorStage = meter.histogramBuilder(RUN_006_METRIC)
                .setUnit("ms")
                .setDescription("Shared RAG vector retrieval duration")
                .setExplicitBucketBoundariesAdvice(TIMER_BUCKETS_MS)
                .build();
        this.ragRerankStage = meter.histogramBuilder(RUN_007_METRIC)
                .setUnit("ms")
                .setDescription("Shared RAG rerank duration")
                .setExplicitBucketBoundariesAdvice(TIMER_BUCKETS_MS)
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
        this.skillStartedTotal = meter.counterBuilder(SKILL_STARTED_TOTAL_METRIC)
                .setUnit("1").setDescription("Admitted skill invocations").build();
        this.skillExecutionTotal = meter.counterBuilder(SKILL_EXECUTION_TOTAL_METRIC)
                .setUnit("1")
                .setDescription("Workflow-bank skill execution terminal count")
                .build();
        this.skillExecutionDuration = meter.histogramBuilder(SKILL_EXECUTION_DURATION_METRIC)
                .setUnit("ms")
                .setDescription("Workflow-bank skill execution duration")
                .setExplicitBucketBoundariesAdvice(TIMER_BUCKETS_MS)
                .build();
        this.skillLoadFailedTotal = meter.counterBuilder(SKILL_LOAD_FAILED_TOTAL_METRIC)
                .setUnit("1")
                .setDescription("Workflow-bank skill load or parse failure count")
                .build();
        this.intentRoutingTotal = meter.counterBuilder(INTENT_ROUTING_TOTAL_METRIC)
                .setUnit("1")
                .setDescription("Workflow-bank layered intent routing classification count")
                .build();
        this.toolExecutionTotal = meter.counterBuilder(TOOL_EXECUTION_TOTAL_METRIC)
                .setUnit("{call}")
                .setDescription("Workflow-bank single-owner tool terminal execution count")
                .build();
        this.externalDependencyDuration = meter.histogramBuilder(EXTERNAL_DEPENDENCY_DURATION_METRIC)
                .setUnit("ms")
                .setDescription("Workflow-bank external dependency and tool duration")
                .setExplicitBucketBoundariesAdvice(TIMER_BUCKETS_MS)
                .build();
        this.requestOutcomeTotal = meter.counterBuilder(REQUEST_OUTCOME_TOTAL_METRIC)
                .setUnit("1")
                .setDescription("Workflow-bank request terminal outcome count for REL-003/REL-006")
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

    void recordRagStages(SharedRagStageTimings stages) {
        if (!isActive()) {
            return;
        }
        var retrieval = stages.retrieval();
        if (retrieval != null) {
            ragVectorStage.record(retrieval.nanos() / 1_000_000d, Attributes.builder()
                    .put(AI_METRIC_ID, "RUN-006").put(AI_METRIC_KIND, "timer")
                    .put(VECTOR_STORE, retrieval.store()).put(INDEX, retrieval.index())
                    .put(TOP_K, Integer.toString(retrieval.topK())).put(QUERY_TYPE, "text")
                    .build());
        }
        var rerank = stages.rerank();
        if (rerank != null) {
            ragRerankStage.record(rerank.nanos() / 1_000_000d, Attributes.of(
                    AI_METRIC_ID, "RUN-007", AI_METRIC_KIND, "timer",
                    RERANK_MODEL, rerank.model(), TOP_K, Integer.toString(rerank.topK()),
                    CANDIDATE_COUNT, Integer.toString(rerank.candidateCount())));
        }
    }

    void recordRagLookup(long elapsedNanos, String retrievalOutcome, SharedRagStageTimings stages) {
        if (!isActive()) {
            return;
        }
        // RUN-008 的 top_k / candidate_count 必须来自共享 RAG 阶段头里真实的重排参数；
        // 拿不到阶段头（旧版本/传输失败）时宁可不打这两个标签，也不拿最终引用条数冒充。
        var durationAttrs = Attributes.builder()
                .put(AI_METRIC_ID, "RUN-008")
                .put(AI_METRIC_KIND, "timer");
        var rerank = stages == null ? null : stages.rerank();
        var retrieval = stages == null ? null : stages.retrieval();
        if (rerank != null) {
            durationAttrs.put(TOP_K, Integer.toString(rerank.topK()));
            durationAttrs.put(CANDIDATE_COUNT, Integer.toString(rerank.candidateCount()));
        } else if (retrieval != null) {
            durationAttrs.put(TOP_K, Integer.toString(retrieval.topK()));
        }
        double elapsedMs = Math.max(0d, elapsedNanos / 1_000_000d);
        ragRetrievalDuration.record(elapsedMs, durationAttrs.build());
        double hit = "HIT".equals(retrievalOutcome) ? 1.0d : 0.0d;
        ragRetrievalHitRate.record(hit, RAG_HIT_RATE_ATTRS);
        String depOutcome = "ERROR".equals(retrievalOutcome) ? "error" : "success";
        recordExternalDependency("rag_vector", depOutcome, elapsedNanos);
    }

    void recordSkillStarted(String skillName) {
        if (isActive()) {
            skillStartedTotal.add(1L, Attributes.of(
                    SKILL_NAME, normalizeText(skillName, "unknown"),
                    SYSTEM_KEY, WorkflowBankApplication.SYSTEM_KEY));
        }
    }

    void recordSkillExecution(String skillName, String outcome, long elapsedNanos) {
        if (!isActive()) {
            return;
        }
        String normalizedSkill = normalizeText(skillName, "unknown");
        String normalizedOutcome = "success".equals(outcome) ? "success" : "error";
        skillExecutionTotal.add(1L, Attributes.of(
                SKILL_NAME, normalizedSkill,
                OUTCOME, normalizedOutcome,
                SYSTEM_KEY, WorkflowBankApplication.SYSTEM_KEY));
        double elapsedMs = Math.max(0d, elapsedNanos / 1_000_000d);
        skillExecutionDuration.record(elapsedMs, Attributes.of(
                SKILL_NAME, normalizedSkill,
                SYSTEM_KEY, WorkflowBankApplication.SYSTEM_KEY));
    }

    void recordSkillLoadFailed(String skillName) {
        recordSkillLoadFailed(skillName, null);
    }

    void recordSkillLoadFailed(String skillName, String errorType) {
        if (!isActive()) {
            return;
        }
        String normalizedSkill = normalizeText(skillName, "unknown");
        if (errorType == null || errorType.isBlank()) {
            skillLoadFailedTotal.add(1L, Attributes.of(
                    SKILL_NAME, normalizedSkill,
                    SYSTEM_KEY, WorkflowBankApplication.SYSTEM_KEY));
            return;
        }
        skillLoadFailedTotal.add(1L, Attributes.of(
                SKILL_NAME, normalizedSkill,
                ERROR_TYPE, normalizeText(errorType, "load_failed"),
                SYSTEM_KEY, WorkflowBankApplication.SYSTEM_KEY));
    }

    void recordIntentRouting(String confidenceBucket, boolean ambiguous) {
        if (!isActive()) {
            return;
        }
        String normalizedBucket = "low".equals(confidenceBucket) ? "low" : "normal";
        intentRoutingTotal.add(1L, Attributes.of(
                CONFIDENCE_BUCKET, normalizedBucket,
                AMBIGUOUS, Boolean.toString(ambiguous),
                CONFIDENCE_THRESHOLD_VERSION, INTENT_CONFIDENCE_THRESHOLD_VERSION,
                SYSTEM_KEY, WorkflowBankApplication.SYSTEM_KEY));
    }

    void recordToolExecution(String toolName, String outcome) {
        if (!isActive()) {
            return;
        }
        String normalizedTool = normalizeText(toolName, "unknown");
        String normalizedOutcome = "success".equals(outcome) ? "success" : "error";
        toolExecutionTotal.add(1L, Attributes.of(
                TOOL_NAME, normalizedTool,
                OUTCOME, normalizedOutcome,
                SYSTEM_KEY, WorkflowBankApplication.SYSTEM_KEY));
    }

    void recordExternalDependency(String dependency, String outcome, long elapsedNanos) {
        if (!isActive()) {
            return;
        }
        String normalizedDependency = dependency != null && ALLOWED_DEPENDENCIES.contains(dependency.trim())
                ? dependency.trim() : "other";
        String normalizedOutcome = "success".equals(outcome) ? "success" : "error";
        double elapsedMs = Math.max(0d, elapsedNanos / 1_000_000d);
        externalDependencyDuration.record(elapsedMs, Attributes.of(
                DEPENDENCY, normalizedDependency,
                OUTCOME, normalizedOutcome,
                SYSTEM_KEY, WorkflowBankApplication.SYSTEM_KEY));
    }

    void recordRequestOutcome(String outcome, String statusClass, String errorType) {
        if (!isActive()) {
            return;
        }
        String normalizedOutcome = outcome != null && ALLOWED_REQUEST_OUTCOMES.contains(outcome.trim())
                ? outcome.trim() : "error";
        String defaultStatusClass = switch (normalizedOutcome) {
            case "success", "fallback", "rejected" -> "2xx";
            case "client_error" -> "4xx";
            default -> "5xx";
        };
        String normalizedStatusClass = statusClass != null && ALLOWED_STATUS_CLASSES.contains(statusClass.trim())
                ? statusClass.trim() : defaultStatusClass;
        String defaultErrorType = "success".equals(normalizedOutcome) ? "none" : normalizedOutcome;
        String normalizedErrorType = normalizeText(errorType, defaultErrorType);
        requestOutcomeTotal.add(1L, Attributes.of(
                OUTCOME, normalizedOutcome,
                STATUS_CLASS, normalizedStatusClass,
                ERROR_TYPE, normalizedErrorType,
                SYSTEM_KEY, WorkflowBankApplication.SYSTEM_KEY));
    }

    boolean isRecordingActive() {
        return isActive();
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
