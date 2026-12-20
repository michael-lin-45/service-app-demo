package com.mobileagent.app.observability.metrics;

import com.mobileagent.app.observability.MetricsRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import static org.assertj.core.api.Assertions.assertThat;

class MetricsRegistryCatalogDelegationTest {

    @Test
    void legacyFacadeKeepsOldMetersAndOffersGovernedIdBasedRecording() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MetricCatalog catalog = new MetricCatalogLoader().load(
                new ClassPathResource("observability/metric-catalog-v1.yaml"));
        MetricRecorder recorder = new MicrometerMetricRecorder(registry, catalog, true);
        MetricsRegistry facade = new MetricsRegistry(registry, recorder);

        facade.recordCounter("legacy.event", "result", "ok");
        facade.recordCatalogCounter("AGT-001", 2,
                "agent_id", "mobile-bank", "workflow_id", "transfer", "environment", "test");
        facade.recordCatalogDuration("RUN-004", 50,
                "provider", "demo", "model", "qwen-max", "modality", "text", "streaming", "true");
        facade.setCatalogGauge("RUN-017", 2);
        facade.setCatalogGauge("RUN-017", 0);

        assertThat(registry.get("deepflux.legacy.event").tag("result", "ok").counter().count()).isEqualTo(1);
        assertThat(registry.get("ai.agent.run.count").tag("workflow_id", "transfer").counter().count()).isEqualTo(2);
        assertThat(registry.get("gen_ai.client.operation.time_to_first_chunk").timer().count()).isEqualTo(1);
        assertThat(registry.get("ai.agent.run.concurrency").gauge().value()).isEqualTo(2.0);
        assertThat(registry.get("ai.agent.run.concurrency").gauge().value()).isEqualTo(0.0);
    }
}
