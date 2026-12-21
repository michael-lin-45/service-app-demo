package com.mobileagent.app.observability.metrics;

import com.mobileagent.app.observability.PlatformInputs;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

@org.junit.jupiter.api.Tag("platform-contract")
class MetricCatalogGeneratorEvidenceValidationTest {

    private static final Path EVIDENCE = PlatformInputs.root().resolve(Path.of("tools", "observability", "metric-implementation-evidence.tsv"));
    private static final Path WORKBOOK = PlatformInputs.root().resolve(Path.of("tools", "observability", "AI_Agent可观测指标体系_整合_0830V10_整改版_0910全链路口径同步_公式修复.xlsx"));

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidEvidenceScenarios")
    void generatorFailsClosedForInvalidEvidence(Scenario scenario) throws Exception {
        Path temporaryDirectory = Files.createTempDirectory(
                Files.createDirectories(Path.of("tmp", "test")), "metric-evidence-negative-");
        Path manifest = temporaryDirectory.resolve("evidence.tsv");
        Path output = temporaryDirectory.resolve("catalog.yaml");
        Files.write(manifest, scenario.mutate(Files.readAllLines(EVIDENCE, StandardCharsets.UTF_8)),
                StandardCharsets.UTF_8);

        ProcessResult result = runGenerator(manifest, output);

        assertThat(result.finished()).as(result.output()).isTrue();
        assertThat(result.exitCode()).as(result.output()).isNotZero();
        assertThat(result.output()).contains(scenario.expectedMessage());
    }

    private static Stream<Scenario> invalidEvidenceScenarios() {
        return Stream.of(
                new Scenario("missing ID", "exactly match the catalog", lines -> {
                    lines.remove(rowIndex(lines, "GOV-016"));
                    return lines;
                }),
                new Scenario("duplicate ID", "Duplicate evidence row", lines -> {
                    lines.add(lines.get(rowIndex(lines, "USG-002")));
                    return lines;
                }),
                new Scenario("unknown ID", "exactly match the catalog", lines -> {
                    replaceColumn(lines, "GOV-016", 0, "UNK-999");
                    return lines;
                }),
                new Scenario("AVAILABLE without producer", "lacks producer_ref", lines -> {
                    replaceColumn(lines, "USG-002", 3, "");
                    return lines;
                }),
                new Scenario("non-existent producer path", "producer_ref does not exist", lines -> {
                    replaceColumn(lines, "USG-002", 3, "missing/producer.java");
                    return lines;
                }),
                new Scenario("implemented derived metric with waiting source", "depends on non-implemented source",
                        lines -> {
                            replaceColumn(lines, "RUN-014", 4, "RUN-015");
                            return lines;
                        }),
                new Scenario("waiting metric without owner", "lacks dependency_owner", lines -> {
                    replaceColumn(lines, "USG-009", 7, "");
                    return lines;
                }));
    }

    /** 子进程每次都要重新解析 233KB 工作簿，本机实测单次 29–63 秒；等待上限按实测留余量。 */
    private static final long PROCESS_TIMEOUT_SECONDS = 120;

    private static ProcessResult runGenerator(Path manifest, Path output) throws Exception {
        String executableName = System.getProperty("os.name").toLowerCase().contains("win")
                ? "java.exe" : "java";
        Path java = Path.of(System.getProperty("java.home"), "bin", executableName);
        ProcessBuilder builder = new ProcessBuilder(
                java.toString(),
                "-Dfile.encoding=UTF-8",
                "tools/observability/MetricCatalogGenerator.java",
                WORKBOOK.toAbsolutePath().toString(),
                output.toAbsolutePath().toString(),
                manifest.toAbsolutePath().toString())
                .directory(PlatformInputs.root().toFile())
                .redirectErrorStream(true);
        builder.environment().put("BANK_SOURCE_ROOT", Path.of("../..").toAbsolutePath().normalize().toString());
        Path uiRepository = UiSourceRepository.root();
        if (uiRepository != null) {
            builder.environment().put("BANK_UI_REPO", uiRepository.toString());
        }
        Process process = builder.start();
        boolean finished = process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        String outputText;
        try (var stream = process.getInputStream()) {
            outputText = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        }
        return new ProcessResult(finished, finished ? process.exitValue() : -1, outputText);
    }

    private static int rowIndex(List<String> lines, String metricId) {
        for (int index = 1; index < lines.size(); index++) {
            if (lines.get(index).startsWith(metricId + "\t")) {
                return index;
            }
        }
        throw new IllegalArgumentException("Metric row not found: " + metricId);
    }

    private static void replaceColumn(
            List<String> lines,
            String metricId,
            int columnIndex,
            String replacement) {
        int rowIndex = rowIndex(lines, metricId);
        String[] columns = lines.get(rowIndex).split("\\t", -1);
        columns[columnIndex] = replacement;
        lines.set(rowIndex, String.join("\t", columns));
    }

    private record Scenario(String name, String expectedMessage, Mutation mutation) {
        private List<String> mutate(List<String> original) {
            return mutation.apply(new ArrayList<>(original));
        }

        @Override
        public String toString() {
            return name;
        }
    }

    @FunctionalInterface
    private interface Mutation {
        List<String> apply(List<String> lines);
    }

    private record ProcessResult(boolean finished, int exitCode, String output) {
    }
}
