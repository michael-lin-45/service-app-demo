package com.mobileagent.app.observability.metrics;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class MetricCatalogGeneratorParityTest {

    @Test
    void generatedCatalogProjectsImplementationEvidenceForAvailableAndWaitingMetrics() throws Exception {
        String yaml = Files.readString(
                Path.of("src/main/resources/observability/metric-catalog-v1.yaml"),
                StandardCharsets.UTF_8);

        assertThat(yaml).contains("catalog_version: \"2026-09-14.4\"");
        assertThat(metricBlock(yaml, "RUN-024"))
                .contains("implementation_method: \"Prometheus recording rule派生\"")
                .contains("evidence_type: \"PROMETHEUS_RULE\"")
                .contains("producer_ref: \"src/main/java/com/mobileagent/app/observability/ObsChatModel.java;")
                .contains("source_signal: \"RUN-014 period token total / REL-016 accepted user turns\"")
                .contains("query_ref: \"observability/backend/src/main/java/com/observability/service/MetricsQueryService.java;")
                .contains("test_ref: \"src/test/java/com/mobileagent/app/observability/metrics/PrometheusGovernedMetricRuleContractTest.java;")
                .contains("dependency_owner: \"N/A\"")
                .contains("missing_contract: \"N/A\"");
        assertThat(metricBlock(yaml, "QLT-003"))
                .contains("evidence_type: \"\"")
                .contains("dependency_owner: \"模型评测平台\"")
                .contains("missing_contract: \"外部测评系统未接入：缺少意图识别标注集、版本和最小样本\"");
        assertThat(metricBlock(yaml, "BUS-001"))
                .contains("display_name: \"主动转人工次数\"")
                .contains("display_unit: \"次\"")
                .contains("collection: \"BankControllerKeywordHandoff\"")
                .contains("source_signal: \"each user message matching the configured human-handoff expressions increments once; no session_id deduplication\"");
    }

    @Test
    void checkedInYamlMustExactlyMatchTheDeterministicWorkbookGenerator() throws Exception {
        Path temporaryDirectory = Files.createTempDirectory(
                Path.of("target"), "metric-catalog-parity-");
        String executableName = System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java";
        Path java = Path.of(System.getProperty("java.home"), "bin", executableName);
        Path generated = temporaryDirectory.resolve("metric-catalog-v1.yaml");

        try {
            Process process = new ProcessBuilder(
                    java.toString(),
                    "-Dfile.encoding=UTF-8",
                    "tools/observability/MetricCatalogGenerator.java",
                    "docs/specs/AI_Agent可观测指标体系_整合_0830V10_整改版_0910全链路口径同步_公式修复.xlsx",
                    generated.toString())
                    .redirectErrorStream(true)
                    .start();

            // JVM 冷启动 + Apache POI 解析 Excel + YAML 序列化在 Windows 上需要 30-40s；
            // 60s 上界足够覆盖慢机器，仍能捕获死锁。
            boolean finished = process.waitFor(60, TimeUnit.SECONDS);
            String output;
            try (var stream = process.getInputStream()) {
                output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
            assertThat(finished).as(output).isTrue();
            assertThat(process.exitValue()).as(output).isZero();
            assertThat(Files.readString(generated, StandardCharsets.UTF_8))
                    .isEqualTo(Files.readString(
                            Path.of("src/main/resources/observability/metric-catalog-v1.yaml"),
                            StandardCharsets.UTF_8));
        } finally {
            // The Java source launcher can briefly retain a Windows file handle after exit.
            // Cleanup is best effort; the ignored target directory is safe to remove later.
            try {
                Files.deleteIfExists(generated);
                Files.deleteIfExists(temporaryDirectory);
            } catch (Exception ignored) {
                // Do not turn a successful parity assertion into a platform cleanup failure.
            }
        }
    }

    private static String metricBlock(String yaml, String metricId) {
        String marker = "  - id: \"" + metricId + "\"";
        int start = yaml.indexOf(marker);
        assertThat(start).as("metric block " + metricId).isGreaterThanOrEqualTo(0);
        int next = yaml.indexOf("\n  - id: ", start + marker.length());
        return next < 0 ? yaml.substring(start) : yaml.substring(start, next);
    }
}
