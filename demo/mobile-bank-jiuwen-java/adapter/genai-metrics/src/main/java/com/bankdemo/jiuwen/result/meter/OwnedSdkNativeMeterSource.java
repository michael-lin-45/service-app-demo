/* Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved. */
package com.bankdemo.jiuwen.result.meter;

import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/** Owns a metrics-only SDK; never registers GlobalOpenTelemetry or replaces a trace provider. */
public final class OwnedSdkNativeMeterSource implements NativeMeterSource, AutoCloseable {
    private final HealthTrackingMetricExporter exporter;
    private final SdkMeterProvider provider;
    private final Meter meter;
    private final AtomicBoolean closed = new AtomicBoolean();
    private CompletableResultCode shutdown;

    public OwnedSdkNativeMeterSource(MetricExporter delegate, Resource resource, Duration interval,
                                     Duration fresh, LongSupplier clock) {
        this(delegate,resource,interval,fresh,clock,"bank.native-execution");
    }
    OwnedSdkNativeMeterSource(MetricExporter delegate, Resource resource, Duration interval,
                             Duration fresh, LongSupplier clock, String scope) {
        Objects.requireNonNull(resource);
        if (interval.isZero() || interval.isNegative()) throw new IllegalArgumentException("METER_INTERVAL_INVALID");
        this.exporter = new HealthTrackingMetricExporter(delegate, fresh, clock);
        var reader = PeriodicMetricReader.builder(exporter).setInterval(interval).build();
        this.provider = SdkMeterProvider.builder().setResource(resource).registerMetricReader(reader).build();
        this.meter = provider.get(scope);
    }

    public static OwnedSdkNativeMeterSource otlp(String endpoint, Resource resource, Duration interval,
                                                Duration fresh, Duration timeout, Map<String,String> headers) {
        return otlp(endpoint,resource,interval,fresh,timeout,headers,"bank.native-execution");
    }
    /** WORKFLOW_SERVER_TURN_V1: fixed scope and delta, using the existing owned lifecycle. */
    public static OwnedSdkNativeMeterSource workflowServerTurnOtlp(String endpoint, Resource resource, Duration interval,
            Duration fresh, Duration timeout, Map<String,String> headers) {
        return otlp(endpoint,resource,interval,fresh,timeout,headers,"openjiuwen.workflow.server.turn.v1",true);
    }
    static OwnedSdkNativeMeterSource genAiOtlp(String endpoint, Resource resource, Duration interval,
                                              Duration fresh, Duration timeout, Map<String,String> headers) {
        return otlp(endpoint,resource,interval,fresh,timeout,headers,GenAiModelMeter.SCOPE);
    }
    static OwnedSdkNativeMeterSource userHandoffOtlp(String endpoint, Resource resource, Duration interval,
            Duration fresh, Duration timeout, Map<String,String> headers) {
        return otlp(endpoint,resource,interval,fresh,timeout,headers,NativeMeterScopes.USER_HANDOFF,true);
    }
    static OwnedSdkNativeMeterSource userRequestOtlp(String endpoint, Resource resource, Duration interval,
            Duration fresh, Duration timeout, Map<String,String> headers) {
        return otlp(endpoint,resource,interval,fresh,timeout,headers,NativeMeterScopes.USER_REQUEST,true);
    }
    static OwnedSdkNativeMeterSource rootTaskStartOtlp(String endpoint, Resource resource, Duration interval,
            Duration fresh, Duration timeout, Map<String,String> headers) {
        return otlp(endpoint,resource,interval,fresh,timeout,headers,NativeMeterScopes.ROOT_TASK_START,true);
    }
    static OwnedSdkNativeMeterSource queryTurnOtlp(String endpoint, Resource resource, Duration interval,
            Duration fresh, Duration timeout, Map<String,String> headers) {
        return otlp(endpoint,resource,interval,fresh,timeout,headers,NativeMeterScopes.QUERY_TURN,true);
    }
    private static OwnedSdkNativeMeterSource otlp(String endpoint, Resource resource, Duration interval,
                                                 Duration fresh, Duration timeout, Map<String,String> headers,String scope) {
        return otlp(endpoint,resource,interval,fresh,timeout,headers,scope,false);
    }
    private static OwnedSdkNativeMeterSource otlp(String endpoint, Resource resource, Duration interval,
            Duration fresh, Duration timeout, Map<String,String> headers,String scope,boolean delta) {
        URI uri;
        try { uri = URI.create(endpoint); }
        catch (RuntimeException invalid) { throw new IllegalArgumentException("METER_ENDPOINT_INVALID"); }
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !"/v1/metrics".equals(uri.getPath())) throw new IllegalArgumentException("METER_ENDPOINT_INVALID");
        if (timeout.isNegative() || timeout.isZero()) throw new IllegalArgumentException("METER_TIMEOUT_INVALID");
        var builder = OtlpHttpMetricExporter.builder().setEndpoint(endpoint).setTimeout(timeout);
        if(delta)builder.setAggregationTemporalitySelector(
                io.opentelemetry.sdk.metrics.export.AggregationTemporalitySelector.deltaPreferred());
        headers.forEach(builder::addHeader);
        var delegate = builder.build();
        try { return new OwnedSdkNativeMeterSource(delegate, resource, interval, fresh, System::nanoTime,scope); }
        catch (RuntimeException invalid) { delegate.close(); throw invalid; }
    }

    @Override public Meter meter() { return meter; }
    @Override public boolean recordingEnabled() { return !closed.get(); }
    @Override public boolean exporting() { return !closed.get() && exporter.exporting(); }
    /** SDK collection completion only; actual nonempty export acceptance is exporting(). */
    public CompletableResultCode forceFlush() {
        if (closed.get()) return CompletableResultCode.ofFailure();
        try { return provider.forceFlush(); }
        catch (RuntimeException unavailable) { return CompletableResultCode.ofFailure(); }
    }
    public synchronized CompletableResultCode shutdown() {
        if (shutdown == null) { closed.set(true); shutdown = provider.shutdown(); }
        return shutdown;
    }
    @Override public void close() { shutdown().join(5, TimeUnit.SECONDS); }
}
