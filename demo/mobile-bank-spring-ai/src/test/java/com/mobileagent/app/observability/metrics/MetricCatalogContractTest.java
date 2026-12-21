package com.mobileagent.app.observability.metrics;

import com.mobileagent.app.observability.PlatformInputs;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class MetricCatalogContractTest {

    private final MetricCatalog catalog = new MetricCatalogLoader().load(
            new ClassPathResource("observability/metric-catalog-v1.yaml"));

    @Test
    void approvedToolTotalKeepsItsGovernedDimensionAfterSourceAdmission() {
        var metric = catalog.require("AGT-020");
        assertThat(metric.canonicalName()).isEqualTo("ai.agent.tool.execution.count");
        assertThat(metric.instrument()).isEqualTo(MetricCatalog.InstrumentType.COUNTER);
        assertThat(metric.unit()).isEqualTo("{call}");
        assertThat(metric.allowedTags()).containsExactly("tool_name");
        assertThat(metric.status()).isEqualTo(MetricCatalog.ImplementationStatus.AVAILABLE);
        assertThat(metric.derivedFormula()).isBlank();
    }

    @Test
    void catalogMustContainTheApproved99UniqueMetricIds() {
        assertThat(catalog.schemaVersion()).isEqualTo("2.0");
        assertThat(catalog.catalogVersion()).isEqualTo("2026-12-12.1");
        assertThat(catalog.metrics()).hasSize(99);
        assertThat(catalog.metrics().stream().map(MetricCatalog.MetricDefinition::id))
                .contains("USG-003", "GOV-016")
                .doesNotHaveDuplicates();
    }

    @Test
    void implementationStatusMustTrackRealClientAndEvaluationEvidence() {
        Map<MetricCatalog.ImplementationStatus, Long> statuses = catalog.metrics().stream()
                .collect(Collectors.groupingBy(
                        MetricCatalog.MetricDefinition::status,
                        Collectors.counting()));

        assertThat(statuses.values().stream().mapToLong(Long::longValue).sum()).isEqualTo(99L);
        assertThat(catalog.require("RUN-001").status())
                .isEqualTo(MetricCatalog.ImplementationStatus.AVAILABLE);
        assertThat(catalog.require("USG-001").status())
                .isEqualTo(MetricCatalog.ImplementationStatus.AVAILABLE);
        assertThat(catalog.require("USG-008").status())
                .isEqualTo(MetricCatalog.ImplementationStatus.AVAILABLE);
        assertThat(catalog.require("QLT-003").status())
                .isEqualTo(MetricCatalog.ImplementationStatus.WAITING_EXTERNAL);
        assertThat(statuses).containsEntry(MetricCatalog.ImplementationStatus.AVAILABLE, 58L);
        assertThat(statuses).containsEntry(MetricCatalog.ImplementationStatus.WAITING_SOURCE, 6L);
        assertThat(statuses.getOrDefault(MetricCatalog.ImplementationStatus.WAITING_EVALUATION, 0L)).isZero();
        assertThat(statuses).containsEntry(MetricCatalog.ImplementationStatus.WAITING_EXTERNAL, 35L);
        assertThat(catalog.metrics().stream()
                .filter(metric -> metric.status() == MetricCatalog.ImplementationStatus.WAITING_EXTERNAL)
                .map(MetricCatalog.MetricDefinition::id))
                .contains("QLT-003", "GOV-001", "GOV-008", "GOV-015");
        assertThat(catalog.require("RUN-024").status()).isEqualTo(MetricCatalog.ImplementationStatus.AVAILABLE);
        assertThat(catalog.require("REL-006").status()).isEqualTo(MetricCatalog.ImplementationStatus.AVAILABLE);
        assertThat(catalog.require("BUS-015").status()).isEqualTo(MetricCatalog.ImplementationStatus.AVAILABLE);
        assertThat(catalog.require("BUS-015").displayUnit()).isEqualTo("%");
        assertThat(catalog.require("BUS-015").aggregation()).isEqualTo("Top-box Rate");
        assertThat(catalog.require("BUS-002").status())
                .isEqualTo(MetricCatalog.ImplementationStatus.AVAILABLE);
        assertThat(catalog.require("RUN-014").displayName()).isEqualTo("周期总Token消耗量");
        assertThat(catalog.require("RUN-014").displayUnit()).isEqualTo("Token");
        assertThat(catalog.require("RUN-014").denominator()).isBlank();
        assertThat(catalog.require("RUN-024").displayName()).isEqualTo("单轮交互平均总Token");
        assertThat(catalog.require("RUN-024").displayUnit()).isEqualTo("Token/轮");
        assertThat(catalog.require("RUN-024").numerator()).contains("RUN-014");
        assertThat(catalog.require("RUN-024").denominator()).contains("有效提问");
        assertThat(catalog.require("BUS-003").status())
                .isEqualTo(MetricCatalog.ImplementationStatus.AVAILABLE);
        assertThat(catalog.require("BUS-008").status())
                .isEqualTo(MetricCatalog.ImplementationStatus.AVAILABLE);
        assertThat(catalog.require("QLT-021").displayName()).isEqualTo("答案点赞数");
        assertThat(catalog.require("QLT-022").displayName()).isEqualTo("答案点踩数");
        assertThat(catalog.require("QLT-021").instrument()).isEqualTo(MetricCatalog.InstrumentType.COUNTER);
        assertThat(catalog.require("QLT-022").instrument()).isEqualTo(MetricCatalog.InstrumentType.COUNTER);
        assertThat(catalog.require("QLT-021").displayUnit()).isEqualTo("条回答");
        assertThat(catalog.require("QLT-021").collection()).contains("AnswerFeedbackEvent");
        assertThat(catalog.require("QLT-023").definition()).contains("最后一次点赞或点踩");
        assertThat(catalog.require("QLT-023").dataSource()).contains("回答呈现/评价埋点");
        assertThat(catalog.require("BUS-002").definition()).contains("最终向用户呈现");
        assertThat(catalog.require("BUS-002").dataSource()).isEqualTo("Agent服务端交互终态事件");
        assertThat(catalog.require("BUS-002").collection()).isEqualTo("TurnOutcomeEvent");
        assertThat(catalog.require("BUS-003").definition()).contains("BUS-002");
        assertThat(catalog.require("BUS-001").displayName()).isEqualTo("主动转人工次数");
        assertThat(catalog.require("BUS-001").displayUnit()).isEqualTo("次");
        assertThat(catalog.require("BUS-001").definition())
                .contains("人工/转人工/转客服/转人工客服/人工客服")
                .contains("不要求客服系统确认");
        assertThat(catalog.require("BUS-001").dataSource()).isEqualTo("Agent服务端用户消息");
        assertThat(catalog.require("BUS-001").collection()).isEqualTo("BankControllerKeywordHandoff");
        assertThat(catalog.require("BUS-007").definition()).contains("提示问");
        assertThat(catalog.require("BUS-008").definition()).contains("提示问点击次数");
        assertThat(catalog.require("BUS-008").collection()).contains("SuggestionImpressionEvent");
        assertThat(catalog.require("BUS-009").status()).isEqualTo(MetricCatalog.ImplementationStatus.AVAILABLE);
        assertThat(catalog.require("BUS-009").displayName()).isEqualTo("业务办理启动用户数");
        assertThat(catalog.require("BUS-009").collection()).contains("BusinessFlowStartedEvent");
        assertThat(catalog.require("BUS-012").status()).isEqualTo(MetricCatalog.ImplementationStatus.AVAILABLE);
        assertThat(catalog.require("BUS-012").definition()).contains("SUCCESS", "ACCEPTED", "24 小时");
        assertThat(catalog.require("BUS-012").collection()).contains("BusinessFlowCompletedEvent");
        assertThat(catalog.require("BUS-017").status()).isEqualTo(MetricCatalog.ImplementationStatus.AVAILABLE);
        assertThat(catalog.require("BUS-017").definition()).contains("去重搜索结果卡片可见曝光数");
        assertThat(catalog.require("BUS-017").collection()).contains("ResultCardImpressionEvent");
        assertThat(catalog.require("BUS-018").status()).isEqualTo(MetricCatalog.ImplementationStatus.AVAILABLE);
        assertThat(catalog.require("BUS-018").displayName()).isEqualTo("业务引导办理次数");
        assertThat(catalog.require("QLT-027").status()).isEqualTo(MetricCatalog.ImplementationStatus.AVAILABLE);
        assertThat(catalog.require("QLT-027").definition()).contains("outcome_reason", "正常闲聊");
        assertThat(catalog.require("QLT-027").collection()).isEqualTo("QuestionSubmitEvent + TurnOutcomeEvent");
        assertThat(catalog.require("REL-005").definition()).contains("StreamChunk.ERROR");
        assertThat(catalog.require("REL-018").definition()).contains("没有任何非空回答");

        assertThat(catalog.metrics().stream()
                .filter(metric -> metric.implementationPriority() == MetricCatalog.ImplementationPriority.LOW)
                .map(MetricCatalog.MetricDefinition::id))
                .containsExactlyInAnyOrder("USG-014", "USG-015", "RUN-015", "RUN-016", "QLT-013", "QLT-016");
    }

    @org.junit.jupiter.api.Tag("platform-contract")
    @Test
    void waitingSourceMetricsMustNotHavePrematureRecordingRules() throws Exception {
        String rules = Files.readString(
                PlatformInputs.root().resolve(Path.of("observability", "prometheus", "recording-rules.yml")));

        assertThat(rules).contains("metric_id: REL-006");
        catalog.metrics().stream()
                .filter(metric -> metric.status() == MetricCatalog.ImplementationStatus.WAITING_SOURCE)
                .map(MetricCatalog.MetricDefinition::id)
                .forEach(id -> assertThat(rules)
                        .doesNotContain("\"metric_id\", \"" + id + "\"")
                        .doesNotContain("metric_id: " + id));
    }

    @org.junit.jupiter.api.Tag("platform-contract")
    @Test
    void externalHandoffMetricsMustNotHavePrematureRecordingRules() throws Exception {
        String rules = Files.readString(
                PlatformInputs.root().resolve(Path.of("observability", "prometheus", "recording-rules.yml")));

        assertThat(rules)
                .doesNotContain("\"metric_id\", \"BUS-002\"")
                .doesNotContain("metric_id: BUS-002")
                .doesNotContain("\"metric_id\", \"BUS-003\"")
                .doesNotContain("metric_id: BUS-003")
                .doesNotContain("workbuddy_ai_agent_fallback_or_chitchat_count_total");
    }

    @Test
    void aliasesAndSharedOtelInstrumentsMustBeExplicit() {
        MetricCatalog.MetricDefinition businessMetric = catalog.require("BUS-019");
        assertThat(businessMetric.canonicalMetricId()).isEqualTo("BUS-019");

        MetricCatalog.MetricDefinition inputTokens = catalog.require("RUN-011");
        MetricCatalog.MetricDefinition outputTokens = catalog.require("RUN-012");
        assertThat(inputTokens.canonicalName()).isEqualTo("gen_ai.client.token.usage");
        assertThat(outputTokens.canonicalName()).isEqualTo(inputTokens.canonicalName());
        assertThat(inputTokens.fixedTags()).containsEntry("gen_ai.token.type", "input");
        assertThat(outputTokens.fixedTags()).containsEntry("gen_ai.token.type", "output");
        assertThat(inputTokens.instrumentDescription()).isNotBlank();
        assertThat(outputTokens.instrumentDescription()).isEqualTo(inputTokens.instrumentDescription());
        assertThat(inputTokens.definition()).isNotEqualTo(outputTokens.definition());
        assertThat(inputTokens.allowedTags()).contains("gen_ai.token.type");

        Map<String, Set<MetricCatalog.InstrumentType>> typesByName = catalog.metrics().stream()
                .collect(Collectors.groupingBy(
                        MetricCatalog.MetricDefinition::canonicalName,
                        Collectors.mapping(MetricCatalog.MetricDefinition::instrument, Collectors.toSet())));
        assertThat(typesByName.values()).allMatch(types -> types.size() == 1);
    }

    @org.junit.jupiter.api.Tag("platform-contract")
    @Test
    void generatedCatalogMustBeBoundToTheExactApprovedWorkbook() throws Exception {
        Path workbook = PlatformInputs.root().resolve(Path.of("tools", "observability", "AI_Agent可观测指标体系_整合_0830V10_整改版_0910全链路口径同步_公式修复.xlsx"));
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        String actual = HexFormat.of().formatHex(digest.digest(Files.readAllBytes(workbook)));
        assertThat(actual).isEqualToIgnoringCase(catalog.sourceSha256());
    }

    @Test
    void schema2MustPreserveSourceSheetAndGovernanceMetadata() throws Exception {
        Map<String, Object> root = loadRawCatalog();
        assertThat(root).containsEntry("metric_count", 99);

        List<Map<String, Object>> metrics = metricRows(root);
        Map<String, Object> usage = row(metrics, "USG-003");
        assertThat(usage).containsEntry("source_sheet", "D1_用户交互");

        Map<String, Object> security = row(metrics, "GOV-012");
        assertThat(security.get("display_name").toString()).contains("SLA");
        assertThat(security)
                .containsEntry("source_sheet", "D7_安全观测治理")
                .containsEntry("classification", "共享安全治理")
                .containsEntry("governance_tier", "core")
                .containsEntry("display_tier", "top_kpi")
                .containsEntry("target_status", "WAITING_SOURCE");

        Map<String, Object> derived = row(metrics, "GOV-002");
        assertThat(derived.get("derived_source_ids")).isEqualTo(List.of("GOV-004"));
        assertThat(derived.get("derived_formula").toString()).contains("GOV-004");
        assertThat(row(metrics, "BUS-008").get("derived_source_ids")).isEqualTo(List.of());
        assertThat(row(metrics, "REL-005").get("derived_source_ids")).isEqualTo(List.of());
    }

    @Test
    void sharedTokenInstrumentsMustCarryOneStablePhysicalDescription() throws Exception {
        List<Map<String, Object>> metrics = metricRows(loadRawCatalog());
        Map<String, Object> input = row(metrics, "RUN-011");
        Map<String, Object> output = row(metrics, "RUN-012");

        assertThat(input).containsKey("instrument_description");
        assertThat(output).containsKey("instrument_description");
        assertThat(input.get("instrument_description").toString()).isNotBlank();
        assertThat(output.get("instrument_description").toString())
                .isEqualTo(input.get("instrument_description").toString());
        assertThat(input.get("definition")).isNotEqualTo(output.get("definition"));
    }

    @Test
    void governedLegacyNamesMustNotCollideWithAnotherCurrentMetricName() throws Exception {
        List<Map<String, Object>> metrics = metricRows(loadRawCatalog());
        Map<String, String> currentOwners = metrics.stream().collect(Collectors.toMap(
                row -> row.get("canonical_name").toString(),
                row -> row.get("id").toString(),
                (left, right) -> left));

        for (Map<String, Object> metric : metrics) {
            String id = metric.get("id").toString();
            @SuppressWarnings("unchecked")
            List<String> legacyNames = (List<String>) metric.get("legacy_canonical_names");
            for (String legacyName : legacyNames) {
                assertThat(currentOwners.get(legacyName))
                        .as("legacy name %s for %s", legacyName, id)
                        .isIn(null, id);
            }
        }
    }

    @Test
    void schema2GovernanceFieldsMustBeTypedAndPhysicalNamesQueryable() {
        MetricCatalog.MetricDefinition security = catalog.require("GOV-016");
        assertThat(security.sourceSheet()).isEqualTo("D7_安全观测治理");
        assertThat(security.classification())
                .isEqualTo(MetricCatalog.MetricClassification.RUNTIME_AUTHORIZATION_CONTROL);
        assertThat(security.governanceTier()).isEqualTo(MetricCatalog.GovernanceTier.CORE);
        assertThat(security.displayTier()).isEqualTo(MetricCatalog.DisplayTier.TOP_KPI);
        assertThat(security.targetStatus()).isEqualTo(MetricCatalog.TargetStatus.WAITING_SOURCE);
        assertThat(security.dataPlane()).isNotBlank();

        assertThat(catalog.physicalCanonicalNames("GOV-001"))
                .containsExactlyInAnyOrder(
                        "ai.agent.security.policy.trigger.count",
                        "ai.agent.security.intercept.count");
        assertThat(catalog.physicalCanonicalNames("BUS-019"))
                .containsExactly("ai.agent.business.retrieval.empty.result.rate");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadRawCatalog() throws Exception {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        try (InputStream input = new ClassPathResource(
                "observability/metric-catalog-v1.yaml").getInputStream()) {
            return (Map<String, Object>) new Yaml(new SafeConstructor(options)).load(input);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> metricRows(Map<String, Object> root) {
        return (List<Map<String, Object>>) root.get("metrics");
    }

    private static Map<String, Object> row(List<Map<String, Object>> rows, String id) {
        return rows.stream()
                .filter(candidate -> id.equals(candidate.get("id")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing metric " + id));
    }
}
