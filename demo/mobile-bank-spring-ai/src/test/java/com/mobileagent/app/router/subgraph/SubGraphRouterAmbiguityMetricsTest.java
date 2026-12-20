package com.mobileagent.app.router.subgraph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.RoutingResult;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.observability.metrics.MetricRecorder;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SubGraphRouterAmbiguityMetricsTest {

    @AfterEach
    void clearTrace() {
        AgentSpanContext.clear();
    }

    @Test
    void recordsOnlyL1ResponsesWithARealBooleanDecision() {
        var meters = new SimpleMeterRegistry();
        try {
            var model = mock(ChatModel.class);
            when(model.call(any(Prompt.class))).thenReturn(
                    response("{\"intent_name\":\"TRANSFER\",\"is_ambiguous\":true}"),
                    response("{\"intent_name\":\"TRANSFER\",\"is_ambiguous\":false}"),
                    response("{\"intent_name\":\"TRANSFER\"}"),
                    response("{\"intent_name\":\"TRANSFER\",\"is_ambiguous\":\"false\"}"),
                    response("{\"is_ambiguous\":true}"),
                    response("invalid")
            ).thenThrow(new IllegalStateException("controlled provider failure"));
            var registry = new SubGraphRegistry(new SubGraphProperties());
            var router = new SubGraphRouter(ChatClient.create(model), registry, new ObjectMapper(),
                    new MetricsRegistry(meters, mock(MetricRecorder.class)));
            var initial = RoutingResult.builder().routeType("SWITCH").build();

            assertThat(route(router, initial).isAmbiguous()).isTrue();
            assertThat(route(router, initial).isAmbiguous()).isFalse();
            assertThat(route(router, initial).getIntentName()).isEqualTo("TRANSFER");
            assertThat(route(router, initial).getIntentName()).isEqualTo("TRANSFER");
            assertThat(route(router, initial).getIntentName()).isEqualTo("UNKNOWN");
            assertThat(route(router, initial).getIntentName()).isEqualTo("UNKNOWN");
            assertThat(route(router, initial).getIntentName()).isEqualTo("UNKNOWN");

            var counters = meters.find("ai.intent.routing.total").counters();
            assertThat(counters).hasSize(2).allSatisfy(counter -> {
                assertThat(counter.count()).isEqualTo(1);
                assertThat(counter.getId().getBaseUnit()).isEqualTo("1");
                assertThat(counter.getId().getTags()).singleElement()
                        .satisfies(tag -> assertThat(tag.getKey()).isEqualTo("ambiguous"));
            });
            assertThat(meters.get("ai.intent.routing.total").tag("ambiguous", "true").counter().count()).isEqualTo(1);
            assertThat(meters.get("ai.intent.routing.total").tag("ambiguous", "false").counter().count()).isEqualTo(1);
        } finally {
            meters.close();
        }
    }

    private static ChatResponse response(String content) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(content))));
    }

    private static RoutingResult route(SubGraphRouter router, RoutingResult phase1) {
        return router.rewriteAndIdentify("test-turn", "test input", phase1, null, null, null,
                "prompts/l1-intention-rules.st", List.of(), "TRANSFER");
    }
}
