package com.mobileagent.app.observability;

import java.util.List;
import java.util.Map;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AgentSpanContextRouterSpanTest {

    private InMemorySpanExporter exporter;
    private SdkTracerProvider tracerProvider;
    private OpenTelemetrySdk sdk;

    @BeforeEach
    void setUp() {
        GlobalOpenTelemetry.resetForTest();
        exporter = InMemorySpanExporter.create();
        tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        sdk = OpenTelemetrySdk.builder().setTracerProvider(tracerProvider).buildAndRegisterGlobal();
        AgentSpanContext.configureGovernedContent(true);
    }

    @AfterEach
    void tearDown() {
        AgentSpanContext.clear();
        sdk.close();
        exporter.close();
        GlobalOpenTelemetry.resetForTest();
    }

    @Test
    void openRouterSpanCreatesNamedL0ParentAndChildLlmNestsUnderIt() {
        AgentSpanContext ctx = AgentSpanContext.openRouterSpan(
                "L0", "DomainRouter", "sess-1", null, "帮我转账给张三");
        Span child = GlobalOpenTelemetry.getTracer("obs-chat-model")
                .spanBuilder("L0:qwen3-30b-a3b")
                .setSpanKind(SpanKind.INTERNAL)
                .startSpan();
        child.end();
        ctx.annotateIntent("TRANSFER", Map.of("routing.mode", "llm_fallback"));
        ctx.commitIntent("TRANSFER", Map.of("routing.mode", "llm_fallback"));

        List<SpanData> spans = exporter.getFinishedSpanItems();
        SpanData parent = named(spans, "L0-DomainRouter");
        SpanData llm = named(spans, "L0:qwen3-30b-a3b");
        assertThat(parent.getAttributes().get(AttributeKey.stringKey("agent.name")))
                .isEqualTo("DomainRouter");
        assertThat(parent.getAttributes().get(AttributeKey.stringKey("agent.layer")))
                .isEqualTo("L0");
        assertThat(parent.getAttributes().get(AttributeKey.stringKey("ai.io.prompt")))
                .contains("[USER]").contains("帮我转账给张三");
        assertThat(parent.getAttributes().get(AttributeKey.stringKey("intent")))
                .isEqualTo("TRANSFER");
        assertThat(parent.getAttributes().get(AttributeKey.stringKey("routing.mode")))
                .isEqualTo("llm_fallback");
        assertThat(llm.getParentSpanId()).isEqualTo(parent.getSpanId());
        assertThat(AgentSpanContext.get()).isNull();
    }

    @Test
    void annotateIntentDoesNotEndEnvelope() {
        AgentSpanContext ctx = AgentSpanContext.openRouterSpan(
                "L0", "DomainRouter", "sess-1", null, "转账");
        ctx.annotateIntent("TRANSFER", Map.of("routing.mode", "deterministic"));

        assertThat(exporter.getFinishedSpanItems()).isEmpty();
        assertThat(AgentSpanContext.envelopeSpan().isRecording()).isTrue();
        assertThat(AgentSpanContext.get()).isSameAs(ctx);
    }

    @Test
    void l1CommitPopsBackToRecordingL0Envelope() {
        AgentSpanContext l0 = AgentSpanContext.openRouterSpan(
                "L0", "DomainRouter", "sess-1", null, "你好");
        AgentSpanContext l1 = AgentSpanContext.openRouterSpan(
                "L1-LLM1", "ContextRouter", "sess-1", null, "你好");
        l1.commitIntent("FOLLOW", Map.of("routing.mode", "llm"));

        assertThat(named(exporter.getFinishedSpanItems(), "L1-ContextRouter")).isNotNull();
        assertThat(AgentSpanContext.envelopeSpan().isRecording()).isTrue();
        assertThat(AgentSpanContext.get()).isSameAs(l0);
    }

    @Test
    void graphSpanParentsToL0EnvelopeAfterL1Commit() {
        AgentSpanContext l0 = AgentSpanContext.openRouterSpan(
                "L0", "DomainRouter", "sess-1", null, "转账给张三100");
        AgentSpanContext l1 = AgentSpanContext.openRouterSpan(
                "L1-LLM2", "SubGraphRouter", "sess-1", null, "转账给张三100");
        l1.commitIntent("TRANSFER", Map.of("routing.mode", "llm"));

        Span graph = GlobalOpenTelemetry.getTracer("mobile-ai-bank-graph")
                .spanBuilder("agent.graph.run bank.transfer")
                .setSpanKind(SpanKind.INTERNAL)
                .setParent(io.opentelemetry.context.Context.current()
                        .with(AgentSpanContext.envelopeSpan()))
                .startSpan();
        graph.end();
        AgentSpanContext.finishEnvelope("请补充收款人");

        List<SpanData> spans = exporter.getFinishedSpanItems();
        SpanData parent = named(spans, "L0-DomainRouter");
        SpanData run = named(spans, "agent.graph.run bank.transfer");
        assertThat(run.getParentSpanId()).isEqualTo(parent.getSpanId());
        assertThat(parent.getAttributes().get(AttributeKey.stringKey("ai.io.response")))
                .contains("请补充收款人");
    }

    @Test
    void contextAndSubGraphRoutersUseLayerAgentNames() {
        AgentSpanContext ctx = AgentSpanContext.openRouterSpan(
                "L1-LLM1", "ContextRouter", "sess-1", null, "你好");
        ctx.commitIntent("FOLLOW", Map.of("routing.mode", "llm"));
        SpanData context = named(exporter.getFinishedSpanItems(), "L1-ContextRouter");
        assertThat(context.getAttributes().get(AttributeKey.stringKey("agent.layer")))
                .isEqualTo("L1-LLM1");
        assertThat(context.getAttributes().get(AttributeKey.stringKey("agent.name")))
                .isEqualTo("ContextRouter");

        AgentSpanContext sub = AgentSpanContext.openRouterSpan(
                "L1-LLM2", "SubGraphRouter", "sess-1", null, "转账");
        sub.commitIntent("TRANSFER", Map.of("routing.mode", "llm"));
        SpanData subSpan = named(exporter.getFinishedSpanItems(), "L1-SubGraphRouter");
        assertThat(subSpan.getAttributes().get(AttributeKey.stringKey("agent.name")))
                .isEqualTo("SubGraphRouter");
    }

    @Test
    void chatServiceRouterSpanIsNamedL1ChatService() {
        AgentSpanContext l0 = AgentSpanContext.openRouterSpan(
                "L0", "DomainRouter", "sess-1", null, "今天天气不错");
        AgentSpanContext l1 = AgentSpanContext.openRouterSpan(
                "L1", "ChatService", "sess-1", null, "今天天气不错");
        l1.commitIntent("CHAT", Map.of("routing.mode", "llm"));
        AgentSpanContext.finishEnvelope("你好");

        SpanData chat = named(exporter.getFinishedSpanItems(), "L1-ChatService");
        assertThat(chat.getAttributes().get(AttributeKey.stringKey("agent.name")))
                .isEqualTo("ChatService");
        assertThat(AgentSpanContext.get()).isNull();
        assertThat(l0).isNotNull();
    }

    @Test
    void recordE2eFirstVisibleWritesEpochOnEnvelopeNotCurrentLlm() {
        AgentSpanContext l0 = AgentSpanContext.openRouterSpan(
                "L0", "DomainRouter", "sess-1", null, "hi");
        Span llm = GlobalOpenTelemetry.getTracer("obs-chat-model")
                .spanBuilder("L0:qwen")
                .startSpan();
        try (var ignored = llm.makeCurrent()) {
            AgentSpanContext.recordE2eFirstVisible(1_700_000_000_123L);
        }
        llm.end();
        AgentSpanContext.finishEnvelope("ok");

        SpanData parent = named(exporter.getFinishedSpanItems(), "L0-DomainRouter");
        SpanData child = named(exporter.getFinishedSpanItems(), "L0:qwen");
        assertThat(parent.getAttributes().get(AttributeKey.stringKey("e2e.first_visible_time")))
                .isEqualTo("1700000000123");
        assertThat(child.getAttributes().get(AttributeKey.stringKey("e2e.first_visible_time")))
                .isNull();
    }

    @Test
    void finishEnvelopeWritesE2eVisibleWhenMissing() {
        AgentSpanContext.openRouterSpan("L0", "DomainRouter", "sess-1", null, "hi");
        AgentSpanContext.finishEnvelope("ok");
        SpanData parent = named(exporter.getFinishedSpanItems(), "L0-DomainRouter");
        assertThat(parent.getAttributes().get(AttributeKey.stringKey("e2e.first_visible_time")))
                .isNotBlank();
    }

    @Test
    void openRouterSpanChatServiceProducesL1ChatService() {
        AgentSpanContext ctx = AgentSpanContext.openRouterSpan(
                "L1", "ChatService", "sess-1", null, "今天天气不错");
        ctx.commitIntent("CHAT", Map.of("routing.mode", "llm"));
        SpanData chat = named(exporter.getFinishedSpanItems(), "L1-ChatService");
        assertThat(chat.getAttributes().get(AttributeKey.stringKey("agent.name")))
                .isEqualTo("ChatService");
        assertThat(chat.getAttributes().get(AttributeKey.stringKey("agent.layer")))
                .isEqualTo("L1");
    }

    @Test
    void clipGovernedContentKeepsTrailingUser() {
        String text = "[SYSTEM] " + "规则".repeat(20000) + "\n[USER] 我想转账\n";
        String clipped = AgentSpanContext.clipGovernedContent(text);
        assertThat(clipped).contains("[USER] 我想转账");
        assertThat(clipped).contains("truncated");
        assertThat(clipped.length()).isLessThanOrEqualTo(
                AgentSpanContext.GOVERNED_CONTENT_MAX_CHARS + "…[truncated]\n".length());
    }

    @Test
    void clipGovernedContentKeepsHistoryAndTrailingUser() {
        String text = "[SYSTEM] " + "规则".repeat(20000)
                + "\n[USER] 上一轮问余额\n[ASSISTANT] 余额 100 元\n[USER] 对比一下稳利宝\n";
        String clipped = AgentSpanContext.clipGovernedContent(text);
        assertThat(clipped).contains("[USER] 对比一下稳利宝");
        assertThat(clipped).contains("上一轮问余额");
        assertThat(clipped).contains("余额 100 元");
        assertThat(clipped).contains("truncated");
        assertThat(clipped).contains("[SYSTEM]");
    }

    @Test
    void clipGovernedContentDoesNotTrimTypicalL0Prompt() {
        String text = "[SYSTEM] " + "规则".repeat(4000)
                + "\n[USER] 查余额\n[ASSISTANT] 100\n[USER] 再转一笔\n";
        assertThat(text.length()).isLessThan(AgentSpanContext.GOVERNED_CONTENT_MAX_CHARS);
        assertThat(AgentSpanContext.clipGovernedContent(text)).isEqualTo(text);
    }

    private static SpanData named(List<SpanData> spans, String name) {
        return spans.stream()
                .filter(span -> span.getName().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing span: " + name));
    }
}
