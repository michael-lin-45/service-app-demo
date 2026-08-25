package com.mobileagent.app.observability.metrics;

import com.mobileagent.app.observability.config.ObservabilityProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ResourceLoader;

@Configuration
public class MetricCatalogConfiguration {

    @Bean
    MetricCatalog metricCatalog(ResourceLoader resourceLoader, ObservabilityProperties properties) {
        return new MetricCatalogLoader().load(
                resourceLoader.getResource(properties.metrics().getCatalog()));
    }

    @Bean
    MetricRecorder metricRecorder(
            MeterRegistry meterRegistry,
            MetricCatalog metricCatalog,
            ObservabilityProperties properties) {
        return new MicrometerMetricRecorder(
                meterRegistry,
                metricCatalog,
                properties.metrics().isStrict());
    }
}
