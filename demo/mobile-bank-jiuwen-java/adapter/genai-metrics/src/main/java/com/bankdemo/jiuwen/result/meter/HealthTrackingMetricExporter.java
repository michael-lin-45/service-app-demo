/* Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved. */
package com.bankdemo.jiuwen.result.meter;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.common.export.MemoryMode;
import io.opentelemetry.sdk.metrics.Aggregation;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import java.time.Duration;
import java.util.Collection;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/** Export completion health; deliberately not proof of downstream persistence. */
final class HealthTrackingMetricExporter implements MetricExporter {
    private final MetricExporter delegate;
    private final long freshNanos;
    private final LongSupplier clock;
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicReference<Completion> latest = new AtomicReference<>(new Completion(0, false, 0));

    HealthTrackingMetricExporter(MetricExporter delegate, Duration fresh, LongSupplier clock) {
        this.delegate = Objects.requireNonNull(delegate);
        this.clock = Objects.requireNonNull(clock);
        this.freshNanos = fresh.toNanos();
        if (freshNanos <= 0) throw new IllegalArgumentException("METER_FRESHNESS_INVALID");
    }

    public boolean exporting() {
        Completion state = latest.get();
        long age = clock.getAsLong() - state.completedAt;
        return state.success && age >= 0 && age < freshNanos;
    }

    @Override public CompletableResultCode export(Collection<MetricData> metrics) {
        long id = sequence.incrementAndGet();
        update(new Completion(id, false, 0));
        try {
            var result = delegate.export(metrics);
            if (result == null) return CompletableResultCode.ofFailure();
            boolean nonempty = metrics != null && !metrics.isEmpty();
            result.whenComplete(() -> update(new Completion(id, nonempty && result.isSuccess(), clock.getAsLong())));
            return result;
        } catch (RuntimeException unavailable) { return CompletableResultCode.ofFailure(); }
    }

    private void update(Completion completed) {
        latest.updateAndGet(old -> completed.id >= old.id ? completed : old);
    }

    @Override public AggregationTemporality getAggregationTemporality(InstrumentType type) { return delegate.getAggregationTemporality(type); }
    @Override public Aggregation getDefaultAggregation(InstrumentType type) { return delegate.getDefaultAggregation(type); }
    @Override public MemoryMode getMemoryMode() { return delegate.getMemoryMode(); }
    @Override public CompletableResultCode flush() {
        try { var result = delegate.flush(); return result == null ? CompletableResultCode.ofFailure() : result; }
        catch (RuntimeException unavailable) { return CompletableResultCode.ofFailure(); }
    }
    @Override public CompletableResultCode shutdown() {
        latest.set(new Completion(sequence.incrementAndGet(), false, 0));
        try { var result = delegate.shutdown(); return result == null ? CompletableResultCode.ofFailure() : result; }
        catch (RuntimeException unavailable) { return CompletableResultCode.ofFailure(); }
    }
    private record Completion(long id, boolean success, long completedAt) { }
}
