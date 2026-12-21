package com.bankdemo.jiuwen.result.meter;

import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.resources.Resource;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OwnedSdkNativeMeterSourceTest {
    private static Resource resource() {
        return Resource.create(Attributes.builder().put("service.name", "owned-meter-fixture")
                .put("system_key", "mobile-bank-jiuwen-java").put("producer.id", "owned-fixture").build());
    }

    @Test
    void actualSdkReaderExportsFirstSampleWithoutRegisteringGlobalAndClosesOnce() {
        var global = GlobalOpenTelemetry.get();
        var exported = new java.util.concurrent.CopyOnWriteArrayList<MetricData>();
        var shutdowns = new AtomicInteger();
        MetricExporter delegate = new Exporter() {
            public CompletableResultCode export(Collection<MetricData> metrics) { exported.addAll(metrics); return CompletableResultCode.ofSuccess(); }
            public CompletableResultCode shutdown() { shutdowns.incrementAndGet(); return CompletableResultCode.ofSuccess(); }
        };
        var source = new OwnedSdkNativeMeterSource(delegate, resource(), Duration.ofHours(1), Duration.ofSeconds(30), System::nanoTime);
        assertThat(source.recordingEnabled()).isTrue();
        assertThat(source.exporting()).isFalse();
        var meter = new OtelNativeExecutionMeter(source.meter(), source::recordingEnabled, source::exporting, false);
        meter.toolExecuted(new TrustedExecution.TrustedToolExecution("owned", 0, "query_balance", "COMPLETED"));
        var flush = source.forceFlush().join(5, TimeUnit.SECONDS);
        assertThat(flush.isSuccess()).isTrue();
        assertThat(source.exporting()).isTrue();
        assertThat(exported).singleElement().satisfies(metric -> {
            assertThat(metric.getName()).isEqualTo(OtelNativeExecutionMeter.TOOL_COUNT_NAME);
            assertThat(metric.getLongSumData().getPoints()).singleElement().satisfies(point -> assertThat(point.getValue()).isEqualTo(1));
            assertThat(metric.getResource().getAttribute(io.opentelemetry.api.common.AttributeKey.stringKey("service.name"))).isEqualTo("owned-meter-fixture");
        });
        assertThat(GlobalOpenTelemetry.get()).isSameAs(global);
        source.close(); source.close();
        assertThat(shutdowns).hasValue(1);
        assertThat(source.recordingEnabled()).isFalse(); assertThat(source.exporting()).isFalse();
        assertThat(source.forceFlush().isSuccess()).isFalse();
    }

    @Test
    void exporterHealthRequiresActualFreshCompletionAndRejectsOutOfOrderSuccess() {
        var clock = new AtomicLong(100);
        var next = new AtomicReference<CompletableResultCode>();
        var delegate = mock(MetricExporter.class);
        when(delegate.getAggregationTemporality(any())).thenReturn(AggregationTemporality.DELTA);
        when(delegate.getDefaultAggregation(any())).thenReturn(io.opentelemetry.sdk.metrics.Aggregation.sum());
        when(delegate.getMemoryMode()).thenReturn(io.opentelemetry.sdk.common.export.MemoryMode.REUSABLE_DATA);
        when(delegate.export(anyCollection())).thenAnswer(call -> next.get());
        var tracked = new HealthTrackingMetricExporter(delegate, Duration.ofNanos(10), clock::get);
        var metrics = List.of(mock(MetricData.class));
        var old = new CompletableResultCode(); next.set(old); tracked.export(metrics);
        assertThat(tracked.exporting()).isFalse();
        next.set(CompletableResultCode.ofFailure()); tracked.export(metrics);
        old.succeed(); assertThat(tracked.exporting()).isFalse();
        next.set(CompletableResultCode.ofSuccess()); tracked.export(metrics); assertThat(tracked.exporting()).isTrue();
        clock.set(111); assertThat(tracked.exporting()).isFalse();
        tracked.export(List.of()); assertThat(tracked.exporting()).isFalse();
        assertThat(tracked.getAggregationTemporality(InstrumentType.COUNTER)).isEqualTo(AggregationTemporality.DELTA);
        assertThat(tracked.getDefaultAggregation(InstrumentType.COUNTER)).isEqualTo(io.opentelemetry.sdk.metrics.Aggregation.sum());
        assertThat(tracked.getMemoryMode()).isEqualTo(io.opentelemetry.sdk.common.export.MemoryMode.REUSABLE_DATA);
        when(delegate.export(anyCollection())).thenThrow(new IllegalStateException("owned exporter failure"));
        assertThat(tracked.export(metrics).isSuccess()).isFalse(); assertThat(tracked.exporting()).isFalse();
    }

    @Test
    void actualHttpOtlpExportsProtobufAndRejectsFailedAcknowledgement() throws Exception {
        var requests = new LinkedBlockingQueue<byte[]>();
        var status = new AtomicInteger(200);
        var type = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/metrics", exchange -> {
            type.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            requests.add(exchange.getRequestBody().readAllBytes());
            exchange.getResponseHeaders().set("Content-Type", "application/x-protobuf");
            exchange.sendResponseHeaders(status.get(), -1); exchange.close();
        });
        server.start();
        try (var source = OwnedSdkNativeMeterSource.otlp("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/metrics",
                resource(), Duration.ofHours(1), Duration.ofSeconds(30), Duration.ofSeconds(3), Map.of())) {
            var meter = new OtelNativeExecutionMeter(source.meter(), source::recordingEnabled, source::exporting, false);
            meter.toolExecuted(new TrustedExecution.TrustedToolExecution("owned-http", 0, "query_balance", "COMPLETED"));
            assertThat(source.forceFlush().join(5, TimeUnit.SECONDS).isSuccess()).isTrue();
            assertThat(source.exporting()).isTrue();
            byte[] body = requests.poll(5, TimeUnit.SECONDS); assertThat(body).isNotEmpty();
            assertThat(type.get()).startsWith("application/x-protobuf");
            var payload = io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest.parseFrom(body);
            var metrics = payload.getResourceMetricsList().stream().flatMap(r -> r.getScopeMetricsList().stream())
                    .flatMap(s -> s.getMetricsList().stream()).toList();
            assertThat(metrics).singleElement().satisfies(metric -> {
                assertThat(metric.getName()).isEqualTo(OtelNativeExecutionMeter.TOOL_COUNT_NAME);
                assertThat(metric.getSum().getDataPointsList()).singleElement().satisfies(point -> {
                    assertThat(point.getAsInt()).isEqualTo(1);
                    assertThat(point.getAttributesList()).singleElement().satisfies(attr -> assertThat(attr.getKey()).isEqualTo("tool_name"));
                });
            });
            status.set(400);
            meter.toolExecuted(new TrustedExecution.TrustedToolExecution("owned-http", 1, "query_balance", "FAILED"));
            // SDK reports collection scheduling complete even when HTTP export failed.
            assertThat(source.forceFlush().join(5, TimeUnit.SECONDS).isDone()).isTrue();
            assertThat(requests.poll(5, TimeUnit.SECONDS)).isNotEmpty();
            assertThat(source.exporting()).isFalse();
        } finally { server.stop(0); }
    }

    static class Exporter implements MetricExporter {
        public AggregationTemporality getAggregationTemporality(InstrumentType type) { return AggregationTemporality.CUMULATIVE; }
        public CompletableResultCode export(Collection<MetricData> metrics) { return CompletableResultCode.ofSuccess(); }
        public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
        public CompletableResultCode shutdown() { return CompletableResultCode.ofSuccess(); }
    }
}
