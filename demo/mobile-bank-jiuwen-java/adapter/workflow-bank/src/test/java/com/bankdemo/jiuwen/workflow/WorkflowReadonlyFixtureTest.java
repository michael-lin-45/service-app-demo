package com.bankdemo.jiuwen.workflow;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowReadonlyFixtureTest {
    @Test
    void rawRecommendationMustMatchThePinnedFixtureFields() {
        var fixture = new P10FixtureSeam("R2", List.of(Map.of("code", "001051", "product", "example", "risk", "R1",
                "nav", "1.0234", "minAmount", "100.00", "currency", "CNY")));
        var normalization = new BankWorkflowComponents("normalize_products", fixture);
        var actual = Map.of("id", "001051", "product", "example", "risk", "R1", "nav", "1.0234",
                "minAmount", "100.00", "currency", "CNY", "buyEnabled", true);
        assertThat(normalization.invoke(wire(actual), (com.openjiuwen.core.session.NodeSessionApi) null, null)).isEqualTo(Map.of("products", fixture.products()));
        var wrong = new java.util.LinkedHashMap<String, Object>(actual);
        wrong.put("nav", "9999.99");
        assertThatThrownBy(() -> normalization.invoke(wire(wrong), (com.openjiuwen.core.session.NodeSessionApi) null, null)).hasMessage("P10_SEAM_TOOL_RESULT_MISMATCH");
        assertThat(new BankWorkflowComponents("validate_risk", fixture).invoke(Map.of("risk", "R3"), (com.openjiuwen.core.session.NodeSessionApi) null, null))
                .isEqualTo(Map.of("risk", "R3", "classification", "UNSUPPORTED"));
    }

    private static Map<String, Object> wire(Map<String, ?> row) {
        return Map.of("raw", Map.of("errCode", 0, "data", Map.of("status", "COMPLETED", "recommendations", List.of(row))));
    }
}
