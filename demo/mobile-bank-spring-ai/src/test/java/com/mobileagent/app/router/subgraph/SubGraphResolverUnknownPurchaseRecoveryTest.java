package com.mobileagent.app.router.subgraph;

import com.mobileagent.app.data.RoutingResolution;
import com.mobileagent.app.data.RoutingResult;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SubGraphResolverUnknownPurchaseRecoveryTest {

    private SubGraphRouter router;
    private SubGraphResolver resolver;

    @BeforeEach
    void setUp() {
        router = mock(SubGraphRouter.class);
        SubGraphRegistry registry = new SubGraphRegistry(new SubGraphProperties());
        registry.register("WEALTH_PURCHASE", "购买理财产品", "product,amount", true, "OPERATION", "购买");
        registry.register("WEALTH_INTERPRET", "理财产品解读", "product", false, "CONSULTATION", "解读");
        resolver = new SubGraphResolver(router, registry);
    }

    @Test
    void unknownFromLlmRecoversPurchaseByKeywords() {
        String user = "我要购买稳利宝稳健版，金额10000元";
        when(router.rewriteAndIdentify(
                anyString(), anyString(), any(), any(),
                nullable(String.class), nullable(String.class), any(), any(), any()))
                .thenReturn(RoutingResult.builder()
                        .routeType("SWITCH")
                        .intentName("UNKNOWN")
                        .rewrittenInput("无活跃意图，必定为新意图")
                        .belongsToDomain(true)
                        .build());

        RoutingResolution resolution = resolver.resolve(
                "sess-1", user, RoutingResult.builder().routeType("SWITCH").build(),
                List.of(), false, null, "prompts/l1-intention-rules.st", "WEALTH");

        assertThat(resolution.getStatus()).isEqualTo(RoutingResolution.RoutingStatus.RESOLVED);
        assertThat(resolution.getIntentName()).isEqualTo("WEALTH_PURCHASE");
        assertThat(resolution.getRewrittenInput()).isEqualTo(user);
    }

    @Test
    void onlyExactSingleProductCardCanRecoverAnUnknownExplanation() {
        when(router.rewriteAndIdentify(anyString(), anyString(), any(), any(),
                nullable(String.class), nullable(String.class), any(), any(), any()))
                .thenReturn(RoutingResult.builder().intentName("UNKNOWN")
                        .rewrittenInput("irrelevant rewrite").belongsToDomain(true).build());
        String text = "解读一下稳利宝稳健版";
        assertThat(resolve(text).getIntentName()).isNull();
        TurnContext.open("s", new TurnContext.Frozen("card", "zh-CN", "WLB-WJ", List.of("WLB-WJ")));
        try {
            assertThat(resolve(text).getIntentName()).isEqualTo("WEALTH_INTERPRET");
            assertThat(resolve(text).getRewrittenInput()).isEqualTo(text);
            assertThat(resolve("Explain 稳利宝稳健版.").getIntentName()).isEqualTo("WEALTH_INTERPRET");
            assertThat(resolve("解读一下其他名称").getIntentName()).isNull();
            assertThat(resolve(text + "再购买100元").getIntentName()).isEqualTo("WEALTH_PURCHASE");
        } finally {
            TurnContext.close("s", "card");
        }
        TurnContext.open("s", new TurnContext.Frozen("multi", "zh-CN", "WLB-WJ", List.of("WLB-WJ", "HTF-WJ")));
        try {
            assertThat(resolve(text).getIntentName()).isNull();
        } finally {
            TurnContext.close("s", "multi");
        }
    }

    private RoutingResolution resolve(String text) {
        return resolver.resolve("s", text, RoutingResult.builder().routeType("SWITCH").build(),
                List.of(), false, null, "prompts/l1-intention-rules.st", "WEALTH");
    }

    @Test
    void unknownWithoutKeywordsStaysRejected() {
        when(router.rewriteAndIdentify(
                anyString(), anyString(), any(), any(),
                nullable(String.class), nullable(String.class), any(), any(), any()))
                .thenReturn(RoutingResult.builder()
                        .intentName("UNKNOWN")
                        .rewrittenInput("基金是什么")
                        .belongsToDomain(true)
                        .build());

        RoutingResolution resolution = resolver.resolve(
                "sess-1", "基金是什么", RoutingResult.builder().routeType("SWITCH").build(),
                List.of(), false, null, "prompts/l1-intention-rules.st", "WEALTH");

        assertThat(resolution.getStatus()).isEqualTo(RoutingResolution.RoutingStatus.REJECTED);
    }
}
