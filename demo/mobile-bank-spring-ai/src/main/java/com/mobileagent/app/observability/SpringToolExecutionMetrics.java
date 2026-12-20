package com.mobileagent.app.observability;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.LongCounter;
import org.springframework.stereotype.Component;

@Component
public final class SpringToolExecutionMetrics {

    public static final String SCOPE = "mobilebank.spring.tool-execution";
    public static final String METRIC = "ai.tool.execution.total";
    private static final AttributeKey<String> TOOL_NAME = AttributeKey.stringKey("tool_name");

    public enum Tool {
        PRODUCT_QUERY("query_products"),
        SCRIPT("execute_script"),
        STATEFUL_SCRIPT("execute_script_stateful");

        private final Attributes attributes;

        Tool(String registeredName) {
            this.attributes = Attributes.of(TOOL_NAME, registeredName);
        }
    }

    private final LongCounter executions;

    public SpringToolExecutionMetrics(OpenTelemetry telemetry) {
        // The governed ingestion path requires an OTLP integer point for AGT-020.
        executions = telemetry.getMeter(SCOPE).counterBuilder(METRIC)
                .setUnit("{call}")
                .setDescription("Completed native Spring bank tool executions")
                .build();
        // Establish the registered series before their first terminal so a cumulative export can
        // show the first execution even when the SDK started before the queried window.
        for (Tool tool : Tool.values()) {
            add(tool, 0);
        }
    }

    public void recordTerminal(Tool tool) {
        add(tool, 1);
    }

    private void add(Tool tool, long delta) {
        try {
            executions.add(delta, tool.attributes);
        } catch (RuntimeException unavailableMetric) {
            // Preserve the native tool result or exception when telemetry is unavailable.
        }
    }
}
