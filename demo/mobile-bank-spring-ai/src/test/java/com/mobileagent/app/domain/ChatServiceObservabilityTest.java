package com.mobileagent.app.domain;

import java.util.List;

import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.observability.AgentSpanContext;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.UserMessage;
import com.mobileagent.app.orchestration.tool.MemoryQueryTool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatServiceObservabilityTest {

    private InMemorySpanExporter exporter;
    private OpenTelemetrySdk sdk;
    private ChatClient chatClient;
    private MemorySessionStateStoreAdapter sessionStore;
    private ChatService chatService;

    @BeforeEach
    void setUp() {
        GlobalOpenTelemetry.resetForTest();
        exporter = InMemorySpanExporter.create();
        SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        sdk = OpenTelemetrySdk.builder().setTracerProvider(tracerProvider).buildAndRegisterGlobal();
        AgentSpanContext.configureGovernedContent(true);
        chatClient = mock(ChatClient.class, Answers.RETURNS_DEEP_STUBS);
        sessionStore = mock(MemorySessionStateStoreAdapter.class);
        when(sessionStore.formatChatHistoryAsMessages(anyString(), anyInt(), any()))
                .thenReturn(List.of(new UserMessage("昨天聊过")));
        when(chatClient.prompt()
                .messages(anyList())
                .toolCallbacks(any(MemoryQueryTool.class))
                .toolContext(anyMap())
                .call()
                .content()).thenReturn("嗯，确实不错");
        chatService = new ChatService(chatClient, sessionStore, mock(MemoryQueryTool.class), 10);
    }

    @AfterEach
    void tearDown() {
        AgentSpanContext.clear();
        sdk.close();
        exporter.close();
        GlobalOpenTelemetry.resetForTest();
    }

    /*
     * 用例输入必须是**不触发任何短路分支**的闲聊句。
     * ChatService.handle 在进入 LLM 分支前依次短路：`HandoffKeyword.matches`（转人工系）与
     * `isUnavailableWeatherCapability`（含"天气"/"气温"）。短路分支不会创建 L1 span、也不会调用 ChatClient，
     * 因此原先的输入"今天天气不错"（含"天气"）会让下面两个用例断言全部落空。
     * 勿改回带"天气"/"人工"字样的输入。
     */
    @Test
    void handleOpensL1ChatServiceAndPassesHistoryAsMessages() {
        AgentSpanContext.openRouterSpan("L0", "DomainRouter", "sess-1", null, "今天心情不错");
        chatService.handle("sess-1", "今天心情不错").blockFirst();
        AgentSpanContext.finishEnvelope("嗯，确实不错");

        List<SpanData> spans = exporter.getFinishedSpanItems();
        assertThat(spans).extracting(SpanData::getName).contains("L1-ChatService");
        verify(sessionStore).formatChatHistoryAsMessages("sess-1", 10, "今天心情不错");
        verify(chatClient, org.mockito.Mockito.atLeastOnce()).prompt();
    }

    @Test
    void handlePassesSystemInMessagesList() {
        AgentSpanContext.openRouterSpan("L0", "DomainRouter", "sess-1", null, "今天心情不错");
        chatService.handle("sess-1", "今天心情不错").blockFirst();

        org.mockito.ArgumentCaptor<List> captor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(chatClient.prompt(), org.mockito.Mockito.atLeastOnce()).messages(captor.capture());
        @SuppressWarnings("unchecked")
        List<org.springframework.ai.chat.messages.Message> sent =
                captor.getAllValues().get(captor.getAllValues().size() - 1);
        assertThat(sent.get(0).getMessageType().name()).isEqualTo("SYSTEM");
        assertThat(sent.get(0).getText()).contains("手机银行助手");
        assertThat(sent.get(sent.size() - 1).getText()).isEqualTo("今天心情不错");
    }

    @Test
    void keywordHandoffOpensL1ChatServiceWithoutLlm() {
        AgentSpanContext.openRouterSpan("L0", "DomainRouter", "sess-1", null, "转人工");
        var chunk = chatService.handle("sess-1", "我要转人工").blockFirst();
        AgentSpanContext.finishEnvelope("handshake");

        assertThat(chunk).isNotNull();
        assertThat(chunk.getContent()).contains("人工客服");
        List<SpanData> spans = exporter.getFinishedSpanItems();
        assertThat(spans).extracting(SpanData::getName).contains("L1-ChatService");
        SpanData l1 = spans.stream().filter(s -> "L1-ChatService".equals(s.getName())).findFirst().orElseThrow();
        assertThat(l1.getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey("intent")))
                .isEqualTo("CHAT");
        assertThat(l1.getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey("routing.mode")))
                .isEqualTo("keyword_handoff");
        assertThat(spans.stream().map(SpanData::getName).noneMatch(n -> n != null && n.contains("ChatService-LLM")))
                .isTrue();
    }

    @Test
    void englishExitGuardReplacesCjkIdentityButKeepsChineseTurn() {
        when(chatClient.prompt().messages(anyList()).toolCallbacks(any(MemoryQueryTool.class))
                .toolContext(anyMap()).call().content())
                .thenReturn("Hello! I'm 商量, your mobile banking assistant.");
        for (String locale : List.of("en-US", "zh-CN")) {
            String turnId = "guard-" + locale;
            com.mobileagent.app.i18n.TurnContext.open("sess-guard",
                    new com.mobileagent.app.i18n.TurnContext.Frozen(turnId, locale, null));
            try {
                var result = chatService.handle("sess-guard", "Hello").blockFirst();
                assertThat(result.getType()).isEqualTo(com.mobileagent.app.data.ChunkType.COMPLETE);
                if (locale.equals("en-US")) {
                    assertThat(result.getContent()).doesNotContain("商量")
                            .contains("mobile banking assistant");
                } else {
                    assertThat(result.getContent()).contains("商量");
                }
            } finally {
                com.mobileagent.app.i18n.TurnContext.close("sess-guard", turnId);
                AgentSpanContext.clear();
            }
        }
    }

    @Test
    void providerFailureUsesFrozenTurnLocaleAndKeepsErrorOutcome() {
        when(chatClient.prompt().messages(anyList()).toolCallbacks(any(MemoryQueryTool.class))
                .toolContext(anyMap()).call().content())
                .thenThrow(new IllegalStateException("simulated provider rejection"));
        for (String locale : List.of("en-US", "zh-CN")) {
            String turnId = "failure-" + locale;
            com.mobileagent.app.i18n.TurnContext.open("sess-error",
                    new com.mobileagent.app.i18n.TurnContext.Frozen(turnId, locale, null));
            try {
                var result = chatService.handle("sess-error", "Hello").blockFirst();
                assertThat(result.getType()).isEqualTo(com.mobileagent.app.data.ChunkType.ERROR);
                assertThat(result.getOutcome()).isEqualTo("error");
                assertThat(result.getOutcomeReason()).isEqualTo("UPSTREAM_ERROR");
                assertThat(result.getErrorMessage()).isEqualTo(locale.equals("en-US")
                        ? "Chat is temporarily unavailable. Please try again later."
                        : "聊天服务暂时不可用，请稍后重试");
            } finally {
                com.mobileagent.app.i18n.TurnContext.close("sess-error", turnId);
                AgentSpanContext.clear();
            }
        }
    }
}
