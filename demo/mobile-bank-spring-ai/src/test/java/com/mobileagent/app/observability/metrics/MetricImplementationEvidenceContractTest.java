package com.mobileagent.app.observability.metrics;

import com.mobileagent.app.observability.PlatformInputs;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

@org.junit.jupiter.api.Tag("platform-contract")
class MetricImplementationEvidenceContractTest {

    private static final Path EVIDENCE = PlatformInputs.root().resolve(Path.of("tools", "observability", "metric-implementation-evidence.tsv"));
    private static final List<String> HEADER = List.of(
            "metric_id",
            "implementation_status",
            "evidence_type",
            "producer_ref",
            "source_signal",
            "query_ref",
            "test_ref",
            "dependency_owner",
            "missing_contract");

    private final MetricCatalog catalog = new MetricCatalogLoader().load(
            new ClassPathResource("observability/metric-catalog-v1.yaml"));

    @Test
    void run008BindsOnlyTheSharedBankProducer() {
        String logical = "src/main/java/com/mobileagent/app/rag/RagPipeline.java";
        assertThat(UiSourceRepository.resolve(logical).toAbsolutePath().normalize())
                .isEqualTo(Path.of("../../demo/shared/bank-products").resolve(logical).toAbsolutePath().normalize())
                .isRegularFile();
    }

    @Test
    void everyCatalogMetricHasStatusAppropriateImplementationEvidence() throws Exception {
        assertThat(EVIDENCE).isRegularFile();
        List<String> lines = Files.readAllLines(EVIDENCE, StandardCharsets.UTF_8);
        assertThat(lines).isNotEmpty();
        assertThat(Arrays.asList(lines.get(0).split("\\t", -1))).containsExactlyElementsOf(HEADER);

        Map<String, EvidenceRow> rows = new LinkedHashMap<>();
        for (int index = 1; index < lines.size(); index++) {
            if (lines.get(index).isBlank()) {
                continue;
            }
            EvidenceRow row = EvidenceRow.parse(lines.get(index), index + 1);
            assertThat(rows.put(row.metricId(), row))
                    .as("duplicate evidence row for %s", row.metricId())
                    .isNull();
        }

        Set<String> catalogIds = catalog.metrics().stream()
                .map(MetricCatalog.MetricDefinition::id)
                .collect(Collectors.toSet());
        assertThat(rows.keySet()).containsExactlyInAnyOrderElementsOf(catalogIds);

        for (MetricCatalog.MetricDefinition metric : catalog.metrics()) {
            EvidenceRow row = rows.get(metric.id());
            assertThat(row.implementationStatus())
                    .as("implementation status for %s", metric.id())
                    .isEqualTo(metric.status().name());
            if (Set.of("AVAILABLE", "PROXY", "ALIAS").contains(row.implementationStatus())) {
                assertThat(row.evidenceType()).as("evidence type for %s", metric.id()).isNotBlank();
                assertThat(row.producerRef()).as("producer for %s", metric.id()).isNotBlank();
                assertThat(row.sourceSignal()).as("source signal for %s", metric.id()).isNotBlank();
                assertThat(row.queryRef()).as("query path for %s", metric.id()).isNotBlank();
                assertThat(row.testRef()).as("test for %s", metric.id()).isNotBlank();
                assertReferencesExist(row.producerRef(), metric.id(), "producer");
                assertReferencesExist(row.queryRef(), metric.id(), "query");
                assertReferencesExist(row.testRef(), metric.id(), "test");
            } else {
                assertThat(row.dependencyOwner()).as("dependency owner for %s", metric.id()).isNotBlank();
                assertThat(row.missingContract()).as("missing contract for %s", metric.id()).isNotBlank();
            }
        }
    }

    private static void assertReferencesExist(String references, String metricId, String kind) {
        for (String reference : references.split(";")) {
            String pathText = reference.strip().split("#", 2)[0];
            Path resolved = UiSourceRepository.resolve(pathText);
            assertThat(resolved)
                    .as("%s reference for %s", kind, metricId)
                    .exists();
        }
    }

    private record EvidenceRow(
            String metricId,
            String implementationStatus,
            String evidenceType,
            String producerRef,
            String sourceSignal,
            String queryRef,
            String testRef,
            String dependencyOwner,
            String missingContract) {

        private static EvidenceRow parse(String line, int lineNumber) {
            String[] columns = line.split("\\t", -1);
            if (columns.length != HEADER.size()) {
                throw new IllegalArgumentException(
                        "Evidence line " + lineNumber + " has " + columns.length + " columns");
            }
            return new EvidenceRow(
                    columns[0].strip(),
                    columns[1].strip(),
                    columns[2].strip(),
                    columns[3].strip(),
                    columns[4].strip(),
                    columns[5].strip(),
                    columns[6].strip(),
                    columns[7].strip(),
                    columns[8].strip());
        }
    }
}
