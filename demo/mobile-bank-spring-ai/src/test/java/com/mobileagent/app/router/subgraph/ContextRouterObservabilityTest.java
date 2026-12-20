package com.mobileagent.app.router.subgraph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.RoutingResult;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class ContextRouterObservabilityTest {

    private InMemorySpanExporter exporter;
    private OpenTelemetrySdk sdk;
    private ChatClient chatClient;
    private ContextRouter router;

    @BeforeEach
    void setUp() {
        GlobalOpenTelemetry.resetForTest();
        exporter = InMemorySpanExporter.create();
        SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        sdk = OpenTelemetrySdk.builder().setTracerProvider(tracerProvider).buildAndRegisterGlobal();
        AgentSpanContext.configureGovernedContent(true);
        chatClient = mock(ChatClient.class);
        router = new ContextRouter(chatClient, mock(SubGraphRegistry.class), new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        AgentSpanContext.clear();
        sdk.close();
        exporter.close();
        GlobalOpenTelemetry.resetForTest();
    }

    @Test
    void noActiveAgentStillOpensContextRouterSpanWithSwitch() {
        AgentSpanContext.openRouterSpan("L0", "DomainRouter", "sess-1", null, "我想转账");
        RoutingResult result = router.route(
                "sess-1", "我想转账", null, false,
                "prompts/l1-context-simple.st", "TRANSFER", List.of(), null);

        assertThat(result.getRouteType()).isEqualTo("SWITCH");
        SpanData span = exporter.getFinishedSpanItems().stream()
                .filter(s -> "L1-ContextRouter".equals(s.getName()))
                .findFirst()
                .orElseThrow();
        assertThat(span.getAttributes().get(AttributeKey.stringKey("intent"))).isEqualTo("SWITCH");
        assertThat(span.getAttributes().get(AttributeKey.stringKey("routing.mode"))).isEqualTo("short_circuit");
        verifyNoInteractions(chatClient);
    }
}
