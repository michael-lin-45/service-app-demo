package com.mobileagent.app.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.observability.SpringToolExecutionMetrics;
import com.mobileagent.app.tools.ExecuteScriptStatefulTool;
import com.mobileagent.app.tools.ExecuteScriptTool;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricDataType;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class SpringToolExecutionMetricsTest {

    @TempDir
    Path projectRoot;

    @Test
    void productionRecommendationToolCountsEachActualReturnOrFailureOnce() throws Exception {
        var reader = InMemoryMetricReader.create();
        try (var provider = SdkMeterProvider.builder().registerMetricReader(reader).build()) {
            var bank = spy(new MockBankingService());
            var tool = new RecommendationSourceGuard.QueryTool(bank, false, metrics(provider));
            var json = new ObjectMapper();

            assertThat(tool.getToolDefinition().name()).isEqualTo("query_products");
            assertCount(reader, "query_products", 0);

            assertThat(json.readTree(tool.call("稳健")).path("success").asBoolean()).isTrue();
            assertCount(reader, "query_products", 1);

            doThrow(new IllegalStateException("controlled bank read failure"))
                    .when(bank).wealthFilter("稳健", null, null, "zh-CN");
            assertThat(json.readTree(tool.call("稳健")).path("success").asBoolean()).isFalse();
            verify(bank, times(2)).wealthFilter("稳健", null, null, "zh-CN");
            assertCount(reader, "query_products", 2);
        }
    }

    @Test
    void registeredScriptToolsCountStartedProcessesAndSkipPreflightRejection() throws Exception {
        Path scripts = Files.createDirectories(projectRoot.resolve("scripts"));
        Files.writeString(scripts.resolve("success.py"), "print('{\"success\":true,\"data\":{\"return_marker\":1}}')");
        Files.writeString(scripts.resolve("failure.py"), "raise SystemExit(12)");

        var reader = InMemoryMetricReader.create();
        try (var provider = SdkMeterProvider.builder().registerMetricReader(reader).build()) {
            var executor = new ScriptExecutor(projectRoot.toString());
            var stateful = new ExecuteScriptStatefulTool(executor, metrics(provider));
            var plain = new ExecuteScriptTool(projectRoot.toString(), metrics(provider));
            assertThat(stateful.call("bash scripts/success.py")).doesNotContain("return_marker");
            assertThat(plain.call("python ../success.py")).doesNotContain("return_marker");
            assertThat(executor.execute("scripts/success.py").isSuccess()).isTrue();
            assertCount(reader, "execute_script", 0);
            assertCount(reader, "execute_script_stateful", 0);

            assertThat(stateful.call("python scripts/success.py --fixture")).contains("return_marker");
            assertCount(reader, "execute_script_stateful", 1);
            assertThat(stateful.call("python scripts/failure.py --fixture")).contains("12");
            assertCount(reader, "execute_script_stateful", 2);

            assertThat(plain.call("python scripts/success.py")).contains("return_marker");
            assertCount(reader, "execute_script", 1);
            assertThat(plain.call("python scripts/failure.py")).contains("12");
            assertCount(reader, "execute_script", 2);
        }
    }

    private static SpringToolExecutionMetrics metrics(SdkMeterProvider provider) {
        return new SpringToolExecutionMetrics(OpenTelemetrySdk.builder().setMeterProvider(provider).build());
    }

    private static void assertCount(InMemoryMetricReader reader, String toolName, long count) {
        assertThat(reader.collectAllMetrics()).singleElement().satisfies(metric -> {
            assertThat(metric.getInstrumentationScopeInfo().getName()).isEqualTo(SpringToolExecutionMetrics.SCOPE);
            assertThat(metric.getName()).isEqualTo(SpringToolExecutionMetrics.METRIC);
            assertThat(metric.getUnit()).isEqualTo("{call}");
            assertThat(metric.getType()).isEqualTo(MetricDataType.LONG_SUM);
            assertThat(metric.getLongSumData().isMonotonic()).isTrue();
            var tags = Attributes.of(AttributeKey.stringKey("tool_name"), toolName);
            assertThat(metric.getLongSumData().getPoints()).filteredOn(point -> tags.equals(point.getAttributes()))
                    .singleElement().satisfies(point -> assertThat(point.getValue()).isEqualTo(count));
        });
    }
}
