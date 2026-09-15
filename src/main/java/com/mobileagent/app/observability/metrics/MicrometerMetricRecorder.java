package com.mobileagent.app.observability.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/** Micrometer adapter that enforces the catalog before creating any time series. */
public final class MicrometerMetricRecorder implements MetricRecorder {

    private static final String GOVERNANCE_ERROR_METRIC = "ai.agent.governance.metric.error.count";
    private static final Set<String> HIGH_CARDINALITY_KEYS = Set.of(
            "user_id", "user.id", "customer_id", "customer.id",
            "session_id", "session.id", "trace_id", "trace.id",
            "run_id", "run.id", "thread_id", "thread.id",
            "prompt", "response", "graph_state", "account_no", "card_no");

    private final MeterRegistry registry;
    private final MetricCatalog catalog;
    private final boolean strict;
    private final Map<MeterKey, Counter> counters = new ConcurrentHashMap<>();
    private final Map<MeterKey, Timer> timers = new ConcurrentHashMap<>();
    private final Map<MeterKey, DistributionSummary> summaries = new ConcurrentHashMap<>();
    private final Map<MeterKey, PeakHoldingGauge> gauges = new ConcurrentHashMap<>();

    public MicrometerMetricRecorder(MeterRegistry registry, MetricCatalog catalog, boolean strict) {
        this.registry = java.util.Objects.requireNonNull(registry, "registry");
        this.catalog = java.util.Objects.requireNonNull(catalog, "catalog");
        this.strict = strict;
    }

    @Override
    public void increment(String metricId, double amount, MetricTags tags) {
        if (!Double.isFinite(amount) || amount < 0) {
            reject("invalid_value", "Counter amount must be finite and non-negative");
            return;
        }
        ResolvedMetric resolved = resolve(metricId, MetricCatalog.InstrumentType.COUNTER, tags);
        if (resolved == null) {
            return;
        }
        MeterKey key = new MeterKey(resolved.definition().canonicalName(), resolved.tags());
        Counter counter = counters.computeIfAbsent(key, ignored -> Counter.builder(key.name())
                .description(resolved.definition().instrumentDescription())
                .tags(toTags(key.tags()))
                .register(registry));
        counter.increment(amount);
    }

    @Override
    public void setGauge(String metricId, double value, MetricTags tags) {
        if (!Double.isFinite(value)) {
            reject("invalid_value", "Gauge value must be finite");
            return;
        }
        ResolvedMetric resolved = resolve(metricId, MetricCatalog.InstrumentType.GAUGE, tags);
        if (resolved == null) {
            return;
        }
        MeterKey key = new MeterKey(resolved.definition().canonicalName(), resolved.tags());
        PeakHoldingGauge state = gauges.computeIfAbsent(key, ignored -> {
            PeakHoldingGauge created = new PeakHoldingGauge();
            Gauge.builder(key.name(), created, PeakHoldingGauge::sample)
                    .description(resolved.definition().instrumentDescription())
                    .tags(toTags(key.tags()))
                    .register(registry);
            return created;
        });
        state.set(value);
    }

    @Override
    public void recordDuration(String metricId, Duration duration, MetricTags tags) {
        if (duration == null || duration.isNegative()) {
            reject("invalid_value", "Duration must be non-negative");
            return;
        }
        ResolvedMetric resolved = resolve(metricId, MetricCatalog.InstrumentType.TIMER, tags);
        if (resolved == null) {
            return;
        }
        MeterKey key = new MeterKey(resolved.definition().canonicalName(), resolved.tags());
        Timer timer = timers.computeIfAbsent(key, ignored -> timer(resolved.definition(), key));
        timer.record(duration);
    }

    @Override
    public void recordValue(String metricId, double value, MetricTags tags) {
        if (!Double.isFinite(value)) {
            reject("invalid_value", "Summary value must be finite");
            return;
        }
        ResolvedMetric resolved = resolve(metricId, MetricCatalog.InstrumentType.DISTRIBUTION_SUMMARY, tags);
        if (resolved == null) {
            return;
        }
        MeterKey key = new MeterKey(resolved.definition().canonicalName(), resolved.tags());
        DistributionSummary summary = summaries.computeIfAbsent(key, ignored -> {
            DistributionSummary.Builder builder = DistributionSummary.builder(key.name())
                    .description(resolved.definition().instrumentDescription())
                    .tags(toTags(key.tags()))
                    .publishPercentileHistogram();
            if (!resolved.definition().percentiles().isEmpty()) {
                builder.publishPercentiles(toArray(resolved.definition().percentiles()));
            }
            return builder.register(registry);
        });
        summary.record(value);
    }

    private Timer timer(MetricCatalog.MetricDefinition definition, MeterKey key) {
        Timer.Builder builder = Timer.builder(key.name())
                .description(definition.instrumentDescription())
                // Micrometer exports Timer values with unit "milliseconds" in this registry;
                // the backend normalizes the long and abbreviated unit spellings 1:1.
                .tags(toTags(key.tags()))
                .publishPercentileHistogram();
        if (!definition.percentiles().isEmpty()) {
            builder.publishPercentiles(toArray(definition.percentiles()));
        }
        if (!definition.bucketsMs().isEmpty()) {
            Duration[] objectives = definition.bucketsMs().stream()
                    .map(value -> Duration.ofNanos(Math.round(value * 1_000_000d)))
                    .toArray(Duration[]::new);
            builder.serviceLevelObjectives(objectives)
                    .minimumExpectedValue(Duration.ofMillis(1))
                    .maximumExpectedValue(objectives[objectives.length - 1]);
        }
        return builder.register(registry);
    }

    private ResolvedMetric resolve(
            String metricId,
            MetricCatalog.InstrumentType expected,
            MetricTags suppliedTags) {
        MetricCatalog.MetricDefinition definition = catalog.find(metricId);
        if (definition == null) {
            reject("unknown_metric_id", "Unknown metric ID: " + metricId);
            return null;
        }
        if (definition.status() == MetricCatalog.ImplementationStatus.WAITING_SOURCE
                || definition.status() == MetricCatalog.ImplementationStatus.WAITING_EVALUATION
                || definition.status() == MetricCatalog.ImplementationStatus.WAITING_EXTERNAL) {
            reject("metric_waiting_source", "Metric is waiting for an authoritative source: " + metricId);
            return null;
        }
        if (definition.instrument() != expected) {
            reject("instrument_type_mismatch",
                    "Metric " + metricId + " uses " + definition.instrument() + ", not " + expected);
            return null;
        }

        Map<String, String> supplied = suppliedTags == null ? Map.of() : suppliedTags.asMap();
        LinkedHashMap<String, String> merged = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : supplied.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            String normalizedKey = key.toLowerCase(Locale.ROOT);
            if (HIGH_CARDINALITY_KEYS.contains(normalizedKey) || !definition.allowedTags().contains(key)) {
                reject("unapproved_tag", "Metric tag is not allowed for " + metricId + ": " + key);
                return null;
            }
            if (value == null || value.isBlank() || value.length() > 128 || containsControl(value)) {
                reject("invalid_tag_value", "Metric tag value is invalid for " + metricId + ": " + key);
                return null;
            }
            merged.put(key, value);
        }
        for (Map.Entry<String, String> fixed : definition.fixedTags().entrySet()) {
            String callerValue = merged.get(fixed.getKey());
            if (callerValue != null && !callerValue.equals(fixed.getValue())) {
                reject("fixed_tag_conflict", "Metric fixed tag conflicts for " + metricId + ": " + fixed.getKey());
                return null;
            }
            merged.put(fixed.getKey(), fixed.getValue());
        }
        // Internal bounded identity labels make Prometheus recording rules catalog-driven.
        // Callers cannot supply or override these labels because they are appended only
        // after the external allow-list validation above.
        merged.put("ai.metric.id", definition.canonicalMetricId());
        merged.put("ai.metric.kind", definition.instrument().name().toLowerCase(Locale.ROOT));
        LinkedHashMap<String, String> sorted = merged.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .collect(LinkedHashMap::new,
                        (map, entry) -> map.put(entry.getKey(), entry.getValue()),
                        LinkedHashMap::putAll);
        return new ResolvedMetric(definition, Map.copyOf(sorted));
    }

    private void reject(String reason, String message) {
        if (strict) {
            throw new IllegalArgumentException(message);
        }
        registry.counter(GOVERNANCE_ERROR_METRIC, "reason", reason).increment();
    }

    private static boolean containsControl(String value) {
        return value.codePoints().anyMatch(Character::isISOControl);
    }

    private static Tags toTags(Map<String, String> tags) {
        List<Tag> result = new ArrayList<>(tags.size());
        tags.forEach((key, value) -> result.add(Tag.of(key, value)));
        result.sort(Comparator.comparing(Tag::getKey));
        return Tags.of(result);
    }

    private static double[] toArray(List<Double> values) {
        return values.stream().mapToDouble(Double::doubleValue).toArray();
    }

    private record ResolvedMetric(MetricCatalog.MetricDefinition definition, Map<String, String> tags) {
    }

    private record MeterKey(String name, Map<String, String> tags) {
    }

    /**
     * Gauge scrape samples the high-watermark since the previous collection.
     * Short-lived in-flight values (RUN-017) are otherwise missed by 15s OTLP export.
     */
    private static final class PeakHoldingGauge {
        private final AtomicReference<Double> current = new AtomicReference<>(0d);
        private final AtomicReference<Double> peak = new AtomicReference<>(0d);

        private void set(double value) {
            current.set(value);
            peak.updateAndGet(previous -> Math.max(previous, value));
        }

        private double sample() {
            Double live = current.get();
            double baseline = live == null ? 0d : live;
            Double reported = peak.getAndSet(baseline);
            return reported == null ? baseline : reported;
        }
    }
}
