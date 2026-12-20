package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.fixture.P10FixtureDataset;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReadonlyRecommendationFixtureGuardTest {
    @ParameterizedTest
    @ValueSource(strings = {"exact", "unbound", "stale", "changed-yield", "purchasable", "ineligible"})
    void onlyThisTurnsExactBoundFixtureCardCanAppear(String mode) throws Exception {
        var eligible = new P10FixtureDataset.Product("P-001", "Private Product", "CNY",
                new BigDecimal("10000.00"), new BigDecimal("3.25"), "R2", true);
        var ineligible = new P10FixtureDataset.Product("P-003", "Higher Risk Product", "CNY",
                new BigDecimal("50000.00"), new BigDecimal("4.10"), "R3", true);
        var fixture = mock(P10FixtureDataset.class);
        when(fixture.eligibleProducts()).thenReturn(List.of(eligible));
        var source = new RecommendationSourceGuard.SourceHook("unbound".equals(mode) ? null : fixture);

        var card = new HashMap<>(("ineligible".equals(mode) ? ineligible : eligible).readOnlyCard());
        if ("changed-yield".equals(mode)) card.put("yieldText", "999.00%");
        if ("purchasable".equals(mode)) card.put("buyEnabled", true);
        String payload = new ObjectMapper().writeValueAsString(Map.of("success", true,
                "content", "Unchecked prose", "verifiedProductCodes", List.of(), "readonlyProducts", List.of(card)));
        var response = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("private-query", "query_products", payload))).build();
        var previous = "stale".equals(mode) ? List.of(response) : List.of();
        var state = new HashMap<>(source.beforeAgent(new OverAllState(Map.of("messages", previous)), null).join());
        state.put("messages", List.of(response));
        var verified = new OverAllState(source.afterAgent(new OverAllState(state), null).join());

        var projection = RecommendationSourceGuard.project(verified, "Model invented 999.00%", "en-US");
        assertThat(projection.rejected()).isTrue();
        assertThat(projection.content()).doesNotContain("Unchecked prose", "999.00%");
        if ("exact".equals(mode)) {
            assertThat(RecommendationSourceGuard.cards(verified)).containsExactly(Map.of(
                    "kind", "products", "products", List.of(eligible.readOnlyCard())));
            var issuer = com.mobileagent.app.observability.ProductInteractionIssuer.fromConfiguration(
                    "mbank-demo", "mobile-ai-bank-agent", "test", java.util.Base64.getEncoder().encodeToString(new byte[32]));
            var emitted = issuer.attach(RecommendationSourceGuard.cards(verified), "accepted-session", "accepted-turn", "WEALTH_RECOMMEND");
            var product = (Map<?, ?>) ((List<?>) emitted.get(0).get("products")).get(0);
            assertThat(product.get("code")).isEqualTo("P-001");
            assertThat((String) product.get("interaction")).startsWith("OBS_INTERACTION_BINDING_V2.");
            assertThat(projection.content()).contains("Private Product (P-001)");
        } else {
            assertThat(RecommendationSourceGuard.cards(verified)).isEmpty();
            assertThat(projection.content()).doesNotContain("P-001", "P-003");
        }
    }
}
