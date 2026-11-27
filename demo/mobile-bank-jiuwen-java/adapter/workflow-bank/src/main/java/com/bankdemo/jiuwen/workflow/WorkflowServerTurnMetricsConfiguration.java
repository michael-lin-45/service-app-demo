package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.NativeMeterSource;
import com.bankdemo.jiuwen.result.meter.OwnedSdkNativeMeterSource;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.resources.Resource;
import java.time.Duration;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Default-off, one Spring owner. Resource identity and source contract are server-owned. */
@Configuration(proxyBeanMethods = false)
class WorkflowServerTurnMetricsConfiguration {
    @FunctionalInterface interface SourceFactory {
        NativeMeterSource create(String endpoint, Resource resource, Duration interval,
                Duration freshness, Duration timeout, Map<String,String> headers);
    }

    @Bean(destroyMethod = "close")
    WorkflowServerTurnMetricsOwner workflowServerTurnMetricsOwner(Environment environment) {
        return configured(environment, OwnedSdkNativeMeterSource::workflowServerTurnOtlp);
    }

    static WorkflowServerTurnMetricsOwner configured(Environment env, SourceFactory factory) {
        if (!env.getProperty(WorkflowServerTurnMetricsOwner.ENABLED, Boolean.class, false))
            return WorkflowServerTurnMetricsOwner.disabled();
        if (!env.getProperty("workflow.bank.input-execution.observation-enabled", Boolean.class, false))
            throw new IllegalArgumentException("WORKFLOW_SERVER_TURN_OWNED_INPUT_REQUIRED");
        String p="workflow.bank.server-turn-metrics.";
        if (!WorkflowServerTurnMetricsOwner.SOURCE.equals(env.getProperty(p+"source-version",WorkflowServerTurnMetricsOwner.SOURCE)))
            throw new IllegalArgumentException("WORKFLOW_SERVER_TURN_SOURCE_VERSION_INVALID");
        String system=env.getProperty(p+"system-key",WorkflowServerTurnMetricsOwner.SYSTEM);
        String service=env.getProperty(p+"service-name",WorkflowServerTurnMetricsOwner.PRODUCER);
        String producer=env.getProperty(p+"producer-id",WorkflowServerTurnMetricsOwner.PRODUCER);
        if (!WorkflowServerTurnMetricsOwner.SYSTEM.equals(system)
                || !WorkflowServerTurnMetricsOwner.PRODUCER.equals(service)
                || !WorkflowServerTurnMetricsOwner.PRODUCER.equals(producer))
            throw new IllegalArgumentException("WORKFLOW_SERVER_TURN_RESOURCE_IDENTITY_INVALID");
        long interval=env.getProperty(p+"interval-ms",Long.class,10000L);
        long freshness=env.getProperty(p+"freshness-ms",Long.class,30000L);
        long timeout=env.getProperty(p+"timeout-ms",Long.class,5000L);
        if (interval<100 || interval>3600000 || freshness<interval || freshness>7200000 || timeout<1 || timeout>30000)
            throw new IllegalArgumentException("WORKFLOW_SERVER_TURN_INTERVAL_INVALID");
        String endpoint=env.getProperty(p+"endpoint",env.getProperty("bank.genai-metrics.endpoint",""));
        String token=env.getProperty("OBS_INGEST_TOKEN","");
        Map<String,String> headers=token.isBlank()?Map.of():Map.of("Authorization","Bearer "+token);
        var resource=Resource.create(Attributes.builder().put("system_key",system)
                .put("service.name",service).put("producer.id",producer).build());
        return WorkflowServerTurnMetricsOwner.create(true,
                ()->factory.create(endpoint,resource,Duration.ofMillis(interval),Duration.ofMillis(freshness),Duration.ofMillis(timeout),headers),
                System::nanoTime);
    }
}
