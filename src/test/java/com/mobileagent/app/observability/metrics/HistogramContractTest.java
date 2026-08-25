package com.mobileagent.app.observability.metrics;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import io.micrometer.core.instrument.distribution.HistogramSnapshot;
import io.micrometer.core.instrument.distribution.ValueAtPercentile;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HistogramContractTest {

    @Test
    void ttftHistogramPublishesCountSumBucketsAndFixedPercentiles() {
        MetricCatalog catalog = new MetricCatalogLoader().load(
                new ClassPathResource("observability/metric-catalog-v1.yaml"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MetricRecorder recorder = new MicrometerMetricRecorder(registry, catalog, true);
        MetricTags tags = MetricTags.of("provider", "demo", "model", "qwen-max", "modality", "text", "streaming", "true");

        for (long millis : new long[]{10, 20, 30, 40, 50, 100, 200, 500}) {
            recorder.recordDuration("RUN-004", Duration.ofMillis(millis), tags);
        }

        Timer timer = registry.get("gen_ai.client.operation.time_to_first_chunk")
                .tags(tags.asMap().entrySet().stream()
                        .flatMap(entry -> java.util.stream.Stream.of(entry.getKey(), entry.getValue()))
                        .toArray(String[]::new))
                .timer();
        HistogramSnapshot snapshot = timer.takeSnapshot();
        assertThat(snapshot.count()).isEqualTo(8);
        assertThat(snapshot.total(TimeUnit.MILLISECONDS)).isEqualTo(950);

        Map<Long, Double> bucketCounts = Arrays.stream(snapshot.histogramCounts())
                .collect(Collectors.toMap(
                        bucket -> Math.round(bucket.bucket(TimeUnit.MILLISECONDS)),
                        CountAtBucket::count));
        assertThat(bucketCounts.get(50L)).isEqualTo(5d);
        assertThat(bucketCounts.get(100L)).isEqualTo(6d);
        assertThat(bucketCounts.get(500L)).isEqualTo(8d);

        Map<Double, Double> percentiles = Arrays.stream(snapshot.percentileValues())
                .collect(Collectors.toMap(
                        ValueAtPercentile::percentile,
                        value -> value.value(TimeUnit.MILLISECONDS)));
        assertThat(percentiles).containsKeys(0.5, 0.95, 0.99);
        assertThat(percentiles.get(0.5)).isBetween(30.0, 60.0);
        assertThat(percentiles.get(0.95)).isBetween(200.0, 550.0);
        assertThat(percentiles.get(0.99)).isBetween(percentiles.get(0.95), 550.0);
    }

    @Test
    void recorderRejectsInstrumentTypeMismatches() {
        MetricCatalog catalog = new MetricCatalogLoader().load(
                new ClassPathResource("observability/metric-catalog-v1.yaml"));
        MetricRecorder recorder = new MicrometerMetricRecorder(new SimpleMeterRegistry(), catalog, true);

        assertThatThrownBy(() -> recorder.increment("RUN-004", 1, MetricTags.empty()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("TIMER");
    }
}
