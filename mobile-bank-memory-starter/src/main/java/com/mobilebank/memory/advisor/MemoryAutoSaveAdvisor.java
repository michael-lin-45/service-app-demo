package com.mobilebank.memory.advisor;

import com.mobilebank.memory.MemoryStoreService;
import com.mobilebank.memory.message.MemoryRecord;
import com.mobilebank.memory.message.MessageType;
import com.mobilebank.memory.session.MemorySessionState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

import java.util.List;

/**
 * MemoryAutoSaveAdvisor — 拦截 ChatClient 调用自动保存消息到 Memory
 *
 * <p>与 explicit 模式互斥。当 memory.strategy.active=advisor 时激活：
 * - 注册到 ChatClient.defaultAdvisors，自动拦截每次 ChatClient 调用
 * - 在 adviseCall/adviseStream 中自动保存 system prompt、user input、assistant response
 * - LevelSavePolicy 决策由 MemoryStoreService.save() 内部闭环</p>
 *
 * <p>Implements both {@link CallAdvisor} and {@link StreamAdvisor} so it can be registered
 * as a single advisor in a {@code ChatClient} pipeline.</p>
 */
public class MemoryAutoSaveAdvisor implements CallAdvisor, StreamAdvisor {

    private static final Logger log = LoggerFactory.getLogger(MemoryAutoSaveAdvisor.class);

    private static final ThreadLocal<String> latestDomainHolder = new ThreadLocal<>();

    private final MemoryStoreService storeService;

    // ==================== RequestContext (inlined from ChatMemoryAdvisor) ====================

    public record RequestContext(
            String userId,
            String sessionId,
            String domain,
            String agent,
            String agentId,
            String agentLevel
    ) {
        public RequestContext(String userId, String sessionId) {
            this(userId, sessionId, null, null, null, null);
        }

        public RequestContext(String userId, String sessionId, String domain, String agent) {
            this(userId, sessionId, domain, agent, agent + "_id", null);
        }
    }

    private static final ThreadLocal<RequestContext> contextHolder = new ThreadLocal<>();

    public static void setContext(RequestContext context) { contextHolder.set(context); }
    public static RequestContext getContext() { return contextHolder.get(); }
    public static void clearContext() { contextHolder.remove(); }

    public static ContextGuard withContext(RequestContext context) {
        setContext(context);
        return new ContextGuard();
    }

    public static class ContextGuard implements AutoCloseable {
        @Override
        public void close() { clearContext(); }
    }

    // ==================== Constructors ====================

    public MemoryAutoSaveAdvisor(MemoryStoreService storeService) {
        this.storeService = storeService;
        log.info("[MemoryAutoSaveAdvisor] initialized with storeService={}",
                storeService.getClass().getSimpleName());
    }

    // ==================== Param management ====================

    public void setParams(String sessionId, String domain, String agent, String agentId, String agentLevel) {
        String userId = extractUserId(sessionId);
        RequestContext context = new RequestContext(userId, sessionId, domain, agent, agentId, agentLevel);
        setContext(context);
    }

    public void setParams(String userId, String sessionId, String domain, String agent, String agentId, String agentLevel) {
        RequestContext context = new RequestContext(userId, sessionId, domain, agent, agentId, agentLevel);
        setContext(context);
    }

    public void clearParams() {
        clearContext();
        latestDomainHolder.remove();
    }

    public void updateDomain(String domain) {
        latestDomainHolder.set(domain);
    }

    private String extractUserId(String sessionId) {
        if (sessionId == null) { return null; }
        return "user_" + sessionId.replace("-", "_");
    }

    // ==================== Advisor metadata ====================

    @Override
    public String getName() { return "MemoryAutoSaveAdvisor"; }

    @Override
    public int getOrder() { return 0; }

    // ==================== CallAdvisor ====================

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest chatClientRequest, CallAdvisorChain chain) {
        RequestContext ctx = getContext();
        String systemPrompt = extractSystemPrompt(chatClientRequest);
        String userInput = extractUserInput(chatClientRequest);

        String effectiveDomain = latestDomainHolder.get();
        if (effectiveDomain == null && ctx != null) { effectiveDomain = ctx.domain(); }

        if (ctx != null && effectiveDomain != null && systemPrompt != null && !systemPrompt.isEmpty()) {
            RequestContext updatedCtx = new RequestContext(
                    ctx.userId(), ctx.sessionId(), effectiveDomain, ctx.agent(), ctx.agentId(), ctx.agentLevel());
            saveSystemMessage(updatedCtx, systemPrompt);
        }

        ChatClientResponse response = chain.nextCall(chatClientRequest);
        String responseContent = extractResponseContent(response);

        if (ctx != null && effectiveDomain != null && responseContent != null && !responseContent.isEmpty()) {
            RequestContext updatedCtx = new RequestContext(
                    ctx.userId(), ctx.sessionId(), effectiveDomain, ctx.agent(), ctx.agentId(), ctx.agentLevel());
            saveAssistantMessage(updatedCtx, responseContent);
            if ("L0".equals(ctx.agentLevel())) {
                saveUserMessage(updatedCtx, userInput);
            }
        }

        clearParams();
        return response;
    }

    // ==================== StreamAdvisor ====================

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest chatClientRequest, StreamAdvisorChain chain) {
        RequestContext ctx = getContext();
        String systemPrompt = extractSystemPrompt(chatClientRequest);
        String userInput = extractUserInput(chatClientRequest);

        String effectiveDomain = latestDomainHolder.get();
        if (effectiveDomain == null && ctx != null) { effectiveDomain = ctx.domain(); }

        final RequestContext finalCtx = ctx;
        final String finalDomain = effectiveDomain;
        final String finalUserInput = userInput;

        if (finalCtx != null && finalDomain != null && systemPrompt != null && !systemPrompt.isEmpty()) {
            RequestContext updatedCtx = new RequestContext(
                    finalCtx.userId(), finalCtx.sessionId(), finalDomain, finalCtx.agent(), finalCtx.agentId(), finalCtx.agentLevel());
            saveSystemMessage(updatedCtx, systemPrompt);
        }

        StringBuilder accumulator = new StringBuilder();
        return chain.nextStream(chatClientRequest)
                .doOnNext(response -> {
                    String chunk = extractResponseContent(response);
                    if (chunk != null) { accumulator.append(chunk); }
                })
                .doOnComplete(() -> {
                    if (finalCtx != null && finalDomain != null) {
                        String responseContent = accumulator.toString();
                        if (responseContent != null && !responseContent.isEmpty()) {
                            RequestContext updatedCtx = new RequestContext(
                                    finalCtx.userId(), finalCtx.sessionId(), finalDomain, finalCtx.agent(), finalCtx.agentId(), finalCtx.agentLevel());
                            saveAssistantMessage(updatedCtx, responseContent);
                            if ("L0".equals(finalCtx.agentLevel())) {
                                saveUserMessage(updatedCtx, finalUserInput);
                            }
                        }
                    }
                    clearParams();
                })
                .doOnError(e -> clearParams());
    }

    // ==================== Save methods (explicit context) ====================

    public void saveSystemMessage(RequestContext ctx, String content) {
        if (ctx == null || content == null || content.isEmpty()) { return; }
        saveMessage(content, MessageType.SYSTEM, ctx);
    }

    public void saveUserMessage(RequestContext ctx, String content) {
        if (ctx == null || content == null || content.isEmpty()) { return; }
        saveMessage(content, MessageType.USER, ctx);
    }

    public void saveAssistantMessage(RequestContext ctx, String content) {
        if (ctx == null || content == null || content.isEmpty()) { return; }
        saveMessage(content, MessageType.ASSISTANT, ctx);
    }

    // ==================== Save methods (ThreadLocal-based, backward compatibility) ====================

    public void saveUserMessage(String content) {
        RequestContext ctx = getContext();
        if (ctx == null) { log.warn("[MemoryAutoSaveAdvisor] No context set, cannot save user message"); return; }
        saveMessage(content, MessageType.USER, ctx);
    }

    public void saveSystemMessage(String content) {
        RequestContext ctx = getContext();
        if (ctx == null) { log.warn("[MemoryAutoSaveAdvisor] No context set, cannot save system message"); return; }
        saveMessage(content, MessageType.SYSTEM, ctx);
    }

    public void saveAssistantMessage(String content) {
        RequestContext ctx = getContext();
        if (ctx == null) { log.warn("[MemoryAutoSaveAdvisor] No context set, cannot save assistant message"); return; }
        saveMessage(content, MessageType.ASSISTANT, ctx);
    }

    // ==================== Inlined save logic ====================

    private void saveMessage(String content, MessageType msgType, RequestContext ctx) {
        if (content == null || content.isEmpty()) { return; }
        MemorySessionState state = new MemorySessionState(ctx.sessionId());
        state.setUserId(ctx.userId());
        // LevelSavePolicy 决策由 MemoryStoreService.save() 内部闭环，Advisor 无需关心 hot/cold
        storeService.save(state, msgType.getValue(), content,
                ctx.agentLevel(), ctx.domain(), ctx.agent(), ctx.agentId());
        log.debug("[MemoryAutoSaveAdvisor] saved msgType={}, agentLevel={}", msgType, ctx.agentLevel());
    }

    // ==================== Load methods ====================

    public List<MemoryRecord> loadRecentRecords(String userId, int limit) {
        return storeService.loadRecentRecords(userId, limit);
    }

    public List<MemoryRecord> loadRecordsByDomain(String userId, String domain, int limit) {
        return storeService.loadRecordsByDomain(userId, domain, limit);
    }

    // ==================== Extraction helpers ====================

    private String extractSystemPrompt(ChatClientRequest request) {
        List<Message> messages = request.prompt().getInstructions();
        if (messages == null) { return null; }
        return messages.stream()
                .filter(m -> m.getMessageType() == org.springframework.ai.chat.messages.MessageType.SYSTEM)
                .map(m -> m.getText())
                .findFirst()
                .orElse(null);
    }

    private String extractUserInput(ChatClientRequest request) {
        List<Message> messages = request.prompt().getInstructions();
        if (messages == null) { return null; }
        return messages.stream()
                .filter(m -> m.getMessageType() == org.springframework.ai.chat.messages.MessageType.USER)
                .map(m -> m.getText())
                .findFirst()
                .orElse(null);
    }

    private String extractResponseContent(ChatClientResponse response) {
        ChatResponse chatResponse = response.chatResponse();
        if (chatResponse == null || chatResponse.getResult() == null) { return null; }
        return chatResponse.getResult().getOutput().getText();
    }

    // ==================== Accessor ====================

    public MemoryStoreService getStoreService() { return storeService; }
}
