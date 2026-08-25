package com.mobileagent.app.observability.metrics;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class MetricCatalogContractTest {

    private final MetricCatalog catalog = new MetricCatalogLoader().load(
            new ClassPathResource("observability/metric-catalog-v1.yaml"));

    @Test
    void catalogMustContainTheApproved84UniqueMetricIds() {
        assertThat(catalog.metrics()).hasSize(84);
        assertThat(catalog.metrics().stream().map(MetricCatalog.MetricDefinition::id))
                .doesNotHaveDuplicates();
    }

    @Test
    void implementationStatusAndGrayPriorityMustMatchApprovedWorkbook() {
        Map<MetricCatalog.ImplementationStatus, Long> statuses = catalog.metrics().stream()
                .collect(Collectors.groupingBy(
                        MetricCatalog.MetricDefinition::status,
                        Collectors.counting()));

        assertThat(statuses).containsExactlyInAnyOrderEntriesOf(Map.of(
                MetricCatalog.ImplementationStatus.AVAILABLE, 58L,
                MetricCatalog.ImplementationStatus.PROXY, 1L,
                MetricCatalog.ImplementationStatus.ALIAS, 1L,
                MetricCatalog.ImplementationStatus.WAITING_EVALUATION, 17L,
                MetricCatalog.ImplementationStatus.WAITING_EXTERNAL, 7L));

        assertThat(catalog.metrics().stream()
                .filter(metric -> metric.implementationPriority() == MetricCatalog.ImplementationPriority.LOW)
                .map(MetricCatalog.MetricDefinition::id))
                .containsExactlyInAnyOrder("USG-014", "USG-015", "RUN-015", "RUN-016", "QLT-013", "QLT-016");
    }

    @Test
    void aliasesAndSharedOtelInstrumentsMustBeExplicit() {
        MetricCatalog.MetricDefinition businessAlias = catalog.require("BUS-019");
        assertThat(businessAlias.canonicalMetricId()).isEqualTo("QLT-011");
        assertThat(businessAlias.canonicalName()).isEqualTo(catalog.require("QLT-011").canonicalName());

        MetricCatalog.MetricDefinition inputTokens = catalog.require("RUN-011");
        MetricCatalog.MetricDefinition outputTokens = catalog.require("RUN-012");
        assertThat(inputTokens.canonicalName()).isEqualTo("gen_ai.client.token.usage");
        assertThat(outputTokens.canonicalName()).isEqualTo(inputTokens.canonicalName());
        assertThat(inputTokens.fixedTags()).containsEntry("gen_ai.token.type", "input");
        assertThat(outputTokens.fixedTags()).containsEntry("gen_ai.token.type", "output");
        assertThat(inputTokens.allowedTags()).contains("gen_ai.token.type");

        Map<String, Set<MetricCatalog.InstrumentType>> typesByName = catalog.metrics().stream()
                .collect(Collectors.groupingBy(
                        MetricCatalog.MetricDefinition::canonicalName,
                        Collectors.mapping(MetricCatalog.MetricDefinition::instrument, Collectors.toSet())));
        assertThat(typesByName.values()).allMatch(types -> types.size() == 1);
    }

    @Test
    void generatedCatalogMustBeBoundToTheExactApprovedWorkbook() throws Exception {
        Path workbook = Path.of("docs", "specs", "AI_Agent可观测指标体系_整合_0819+安全-落地修订0825.xlsx");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        String actual = HexFormat.of().formatHex(digest.digest(Files.readAllBytes(workbook)));
        assertThat(actual).isEqualToIgnoringCase(catalog.sourceSha256());
    }
}
