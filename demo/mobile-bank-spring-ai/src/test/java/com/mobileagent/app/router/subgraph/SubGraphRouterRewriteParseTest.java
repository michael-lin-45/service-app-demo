package com.mobileagent.app.router.subgraph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.RoutingResult;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class SubGraphRouterRewriteParseTest {

    @Test
    void missingRewrittenInputUsesUserUtteranceNotPhase1Reasoning() {
        SubGraphRouter router = new SubGraphRouter(
                mock(ChatClient.class), mock(SubGraphRegistry.class), new ObjectMapper());
        RoutingResult phase1 = RoutingResult.builder()
                .routeType("SWITCH")
                .reasoning("无活跃意图，必定为新意图")
                .build();
        String user = "我要购买稳利宝稳健版，金额10000元";

        RoutingResult parsed = router.parseRewriteResponse(
                "{\"intent_name\":\"UNKNOWN\"}", phase1, user);

        assertThat(parsed.getIntentName()).isEqualTo("UNKNOWN");
        assertThat(parsed.getRewrittenInput()).isEqualTo(user);
    }
}
