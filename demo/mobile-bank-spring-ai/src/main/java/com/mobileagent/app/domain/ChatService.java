package com.mobileagent.app.domain;

import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.observability.HandoffKeyword;
import com.mobileagent.app.orchestration.tool.MemoryQueryTool;
import com.mobileagent.app.util.ChatPromptComposer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

/**
 * 闲聊L1 Service - 直接使用大模型与用户聊天
 *
 * - 无ContextRouter, 无SubGraphRouter, 无RoutingService
 * - 无activeThread, 无suspendedAgents
 * - 直接用ChatClient与用户对话
 * - 从 MemorySessionStateStoreAdapter 读取对话历史
 */
@Slf4j
@Service
public class ChatService implements DomainHandler {

    private final ChatClient chatChatClient;
    private final MemorySessionStateStoreAdapter globalSessionStore;
    private final ToolCallback memoryQueryTool;
    private final int chatMaxPairs;

    public ChatService(@Qualifier("chatChatClient") ChatClient chatChatClient,
                       MemorySessionStateStoreAdapter globalSessionStore,
                       MemoryQueryTool memoryQueryTool,
                       @Value("${routing.history.chat-max-pairs:10}") int chatMaxPairs) {
        this.chatChatClient = chatChatClient;
        this.globalSessionStore = globalSessionStore;
        this.memoryQueryTool = memoryQueryTool;
        this.chatMaxPairs = chatMaxPairs;
    }

    @Override
    public Flux<StreamChunk> handle(String sessionId, String userInput) {
        var frozenTurn = com.mobileagent.app.i18n.TurnContext.current();
        if (frozenTurn == null) {
            frozenTurn = com.mobileagent.app.i18n.TurnContext.soleForSession(sessionId);
        }
        final String turnLocale = frozenTurn == null
                ? com.mobileagent.app.i18n.AppLocale.ZH : frozenTurn.locale();
        log.info("[ChatService] Request accepted: inputChars={}",
                userInput == null ? 0 : userInput.length());

        if (HandoffKeyword.matches(userInput)) {
            AgentSpanContext spanContext = AgentSpanContext.openRouterSpan(
                    "L1", "ChatService", sessionId, null, userInput);
            spanContext.commitIntent("CHAT", Map.of("routing.mode", "keyword_handoff"));
            return Flux.just(StreamChunk.complete("CHAT", com.mobileagent.app.i18n.Messages.get("handoff.reply", turnLocale))
                    .withOutcome("fallback", "DEPENDENCY_UNAVAILABLE"));
        }

        if (isUnavailableWeatherCapability(userInput)) {
            return Flux.just(StreamChunk.complete(
                            "CHAT",
                            "抱歉，我是手机银行助手，暂时无法提供天气查询服务。您可以关注手机自带的天气应用获取实时气象信息。")
                    .withOutcome("fallback", "DEPENDENCY_UNAVAILABLE"));
        }

        try {
            long startMs = System.currentTimeMillis();

            List<Message> history = globalSessionStore.formatChatHistoryAsMessages(sessionId, chatMaxPairs, userInput);
            List<Message> promptMessages = ChatPromptComposer.compose(com.mobileagent.app.i18n.AppLocale.isEnglish(turnLocale)
                    ? com.mobileagent.app.i18n.PromptTemplateResolver.resolve("chat-service", turnLocale) : SYSTEM_PROMPT, history, userInput);

            AgentSpanContext spanContext = AgentSpanContext.openRouterSpan(
                    "L1", "ChatService", sessionId, null, userInput);
            String content;
            try {
                content = chatChatClient.prompt()
                        .messages(promptMessages)
                        .toolCallbacks(memoryQueryTool)
                        .toolContext(Map.of("sessionId", sessionId))
                        .call()
                        .content();
                spanContext.commitIntent("CHAT", Map.of("routing.mode", "llm"));
            } catch (Exception e) {
                spanContext.commitIntent("CHAT", Map.of("routing.mode", "llm_error"));
                throw e;
            }
            long elapsedMs = System.currentTimeMillis() - startMs;
            log.info("[ChatService] LLM call completed in {}ms", elapsedMs);

            // Deterministic English-exit guard: the English locale must never expose Chinese
            // characters, including a provider identity leaked by the model itself.
            if (com.mobileagent.app.i18n.AppLocale.isEnglish(turnLocale) && containsCjk(content)) {
                log.warn("[ChatService] chat.english_language_guard triggered: chars={}, cjk={}",
                        content.length(), cjkCount(content));
                content = ENGLISH_LANGUAGE_FALLBACK;
            }

            return Flux.just(StreamChunk.complete("CHAT", content));

        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            // Provider messages can contain sensitive payloads; log the exception type only.
            log.error("[ChatService] Error handling chat: errType={}", e.getClass().getSimpleName());
            return Flux.just(StreamChunk.error(com.mobileagent.app.i18n.Messages.get("error.chat.unavailable", turnLocale))
                    .withOutcome("error", "UPSTREAM_ERROR"));
        }
    }

    @Override
    public String getDomainName() {
        return "闲聊";
    }

    private static boolean isUnavailableWeatherCapability(String userInput) {
        return userInput != null && (userInput.contains("天气") || userInput.contains("气温"));
    }

    private static boolean containsCjk(String text) {
        return cjkCount(text) > 0;
    }

    private static int cjkCount(String text) {
        if (text == null) return 0;
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 0x3400 && c <= 0x9FFF) || (c >= 0xF900 && c <= 0xFAFF)) {
                count++;
            }
        }
        return count;
    }

    private static final String ENGLISH_LANGUAGE_FALLBACK =
            "I'm your mobile banking assistant. I can help with products, transfers, and account questions. "
                    + "What would you like to do?";

    private static final String SYSTEM_PROMPT = """
            你是一个专业的手机银行助手。你的能力包括:
            1. 闲聊: 与用户自然对话
            2. 银行知识FAQ: 回答银行业务相关问题，如:
               - 解释概念: "什么是风险等级"、"什么是理财产品"、"什么是账单周期"
               - 说明流程: "怎么转账"、"如何查询账单"
               - 通用咨询: "理财有风险吗"、"活期和定期有什么区别"
            3. 引导: 当用户表达具体操作需求时，引导他们使用对应功能

            回答原则:
            - 简洁专业，不超过3句话
            - 涉及具体操作时，引导用户直接说出需求(如"您可以说'帮我转账'")
            - 不确定的信息不要编造，建议用户咨询客服
            """;
}
