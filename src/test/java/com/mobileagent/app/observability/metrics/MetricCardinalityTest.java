package com.mobileagent.app.observability.metrics;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MetricCardinalityTest {

    private MetricCatalog catalog;
    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        catalog = new MetricCatalogLoader().load(new ClassPathResource("observability/metric-catalog-v1.yaml"));
        registry = new SimpleMeterRegistry();
    }

    @Test
    void strictModeRejectsUnknownMetricsAndUnapprovedTags() {
        MetricRecorder recorder = new MicrometerMetricRecorder(registry, catalog, true);

        assertThatThrownBy(() -> recorder.increment("UNKNOWN-001", 1, MetricTags.empty()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown metric ID");
        assertThatThrownBy(() -> recorder.increment("AGT-001", 1,
                MetricTags.of("session_id", "unbounded-session-value")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not allowed");
        assertThat(registry.getMeters()).isEmpty();
    }

    @Test
    void tokenViewsShareOneInstrumentAndUseARequiredBoundedTag() {
        MetricRecorder recorder = new MicrometerMetricRecorder(registry, catalog, true);
        MetricTags tags = MetricTags.of("model", "qwen-max", "modality", "text", "agent_id", "mobile-bank");

        recorder.increment("RUN-011", 120, tags);
        recorder.increment("RUN-012", 35, tags);

        assertThat(registry.get("gen_ai.client.token.usage")
                .tag("gen_ai.token.type", "input").counter().count()).isEqualTo(120);
        assertThat(registry.get("gen_ai.client.token.usage")
                .tag("gen_ai.token.type", "output").counter().count()).isEqualTo(35);
    }

    @Test
    void exportedSeriesCarriesBoundedCatalogIdentityForRecordingRules() {
        MetricRecorder recorder = new MicrometerMetricRecorder(registry, catalog, true);

        recorder.increment("AGT-001", 1,
                MetricTags.of("agent_id", "mobile-bank", "workflow_id", "transfer",
                        "environment", "test", "entrypoint", "chat"));

        assertThat(registry.get("ai.agent.run.count")
                .tag("ai.metric.id", "AGT-001")
                .tag("ai.metric.kind", "counter")
                .counter()
                .count()).isEqualTo(1);
    }

    @Test
    void productionLenientModeDropsBadTelemetryAndCountsGovernanceErrors() {
        MetricRecorder recorder = new MicrometerMetricRecorder(registry, catalog, false);

        recorder.increment("UNKNOWN-001", 1, MetricTags.empty());
        recorder.increment("AGT-001", 1, MetricTags.of("trace_id", "unbounded-trace-value"));

        assertThat(registry.get("ai.agent.governance.metric.error.count")
                .tag("reason", "unknown_metric_id").counter().count()).isEqualTo(1);
        assertThat(registry.get("ai.agent.governance.metric.error.count")
                .tag("reason", "unapproved_tag").counter().count()).isEqualTo(1);
        assertThat(registry.find("ai.agent.run.count").counter()).isNull();
    }
}
