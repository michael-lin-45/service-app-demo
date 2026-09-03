package com.mobileagent.app.observability.metrics;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class PrometheusGovernedMetricRuleContractTest {

    private static final Path RULES = Path.of(
            "observability", "prometheus", "recording-rules.yml");

    @Test
    void strictDerivedRulesUseAuthoritativeProducedDenominators() throws Exception {
        String rules = Files.readString(RULES, StandardCharsets.UTF_8);

        assertThat(rules).contains(
                "metric_id: AGT-002",
                "metric_id: REL-001",
                "metric_id: REL-005",
                "metric_id: QLT-011");

        assertThat(section(rules, "# RUN-014", "# REL-018"))
                .contains("metric_id=\"REL-016\"")
                .doesNotContain("输入+输出总量，不除轮次");
        assertThat(section(rules, "# REL-018", "# AGT-002"))
                .contains("workbuddy_llm_operation_duration_milliseconds_count")
                .doesNotContain("workbuddy_agent_intent_recognized_total");
        assertThat(section(rules, "# QLT-011", null))
                .contains("workbuddy_deepflux_rag_retrieval_hit_rate_sum")
                .contains("workbuddy_deepflux_rag_retrieval_hit_rate_count");
    }

    private static String section(String source, String marker, String nextMarker) {
        int start = source.indexOf(marker);
        assertThat(start).as("missing marker %s", marker).isGreaterThanOrEqualTo(0);
        int end = nextMarker == null ? source.length() : source.indexOf(nextMarker, start + marker.length());
        assertThat(end).as("missing next marker %s", nextMarker).isGreaterThan(start);
        return source.substring(start, end);
    }
}
