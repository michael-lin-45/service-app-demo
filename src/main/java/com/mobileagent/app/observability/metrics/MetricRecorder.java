package com.mobileagent.app.observability.metrics;

import java.time.Duration;

/** Type-safe application-side recording port. Derived metrics stay in the fact/aggregation plane. */
public interface MetricRecorder {

    void increment(String metricId, double amount, MetricTags tags);

    void setGauge(String metricId, double value, MetricTags tags);

    void recordDuration(String metricId, Duration duration, MetricTags tags);

    void recordValue(String metricId, double value, MetricTags tags);
}
