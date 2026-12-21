package com.mobileagent.app.observability.metrics;

import com.mobileagent.app.observability.PlatformInputs;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

@org.junit.jupiter.api.Tag("platform-contract")
class PrometheusGovernedMetricRuleContractTest {

    private static final Path RULES = PlatformInputs.root().resolve(Path.of("observability", "prometheus", "recording-rules.yml"));

    @Test
    void strictDerivedRulesUseAuthoritativeProducedDenominators() throws Exception {
        String rules = Files.readString(RULES, StandardCharsets.UTF_8);

        assertThat(rules).contains(
                "metric_id: AGT-002",
                "metric_id: REL-001",
                "metric_id: REL-005",
                "metric_id: QLT-011");

        assertThat(section(rules, "# RUN-011 / RUN-012", "# RUN-014"))
                .contains("ai_metric_id=\"RUN-011\"")
                .contains("ai_metric_id=\"RUN-012\"")
                .doesNotContain("workbuddy_llm_token_input_total")
                .doesNotContain("workbuddy_llm_token_output_total");

        assertThat(section(rules, "# RUN-014", "# RUN-024"))
                .contains("workbuddy:metric:window_value{metric_id=\"RUN-011\"")
                .contains("workbuddy:metric:window_value{metric_id=\"RUN-012\"")
                .doesNotContain("ai_metric_id=\"REL-016\"")
                .doesNotContain("workbuddy_llm_token_input_total")
                .doesNotContain("workbuddy_llm_token_output_total")
                .doesNotContain("== 0")
                .doesNotContain("or\n");
        assertThat(section(rules, "# RUN-024", "# REL-018"))
                .contains("metric_id=\"RUN-014\"")
                .contains("ai_metric_id=\"REL-016\"")
                .doesNotContain("success")
                .doesNotContain("RUN-020");
        assertThat(section(rules, "# REL-018", "# AGT-002"))
                .contains("workbuddy_llm_call_failed_total")
                .contains("workbuddy_llm_call_started_total")
                .contains("or")
                .doesNotContain("workbuddy_llm_operation_duration_milliseconds_count")
                .doesNotContain("workbuddy_agent_intent_recognized_total");
        assertThat(section(rules, "# AGT-002", "# REL-001"))
                .contains("or")
                .contains("metric_id=\"AGT-001\"")
                .contains("result=\"completed\"");
        assertThat(section(rules, "# REL-005", "# QLT-011"))
                .contains("or")
                .contains("metric_id=\"REL-016\"");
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
