package com.mobileagent.app.controller;

import com.mobileagent.app.data.ChunkType;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.domain.DomainHandler;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.infrastructure.SseOutputAdapter;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.observability.AgentSpanScope;
import com.mobileagent.app.observability.HandoffKeyword;
import com.mobileagent.app.observability.ObservabilityMetrics;
import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.observability.SessionBridge;
import com.mobileagent.app.observability.TurnLifecycleMetrics;
import com.mobileagent.app.router.registry.DomainServiceRegistry;
import com.mobileagent.app.router.domain.DomainRouter;
import io.opentelemetry.api.trace.Span;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 银行主控制器 - L0调度层
 *
 * 架构 (L0→L1→L2):
 * 1. L0: DomainRouter判断领域(WEALTH/TRANSFER/BILL/UNSUPPORTED/CHAT)
 * 2. 分发到L1 Service
 * 3. L1: 各领域Service内部路由(FOLLOW/RESUME等) + 自管状态
 * 4. L2: 子智能体Graph执行
 *
 * REROUTE机制:
 * - L1返回REROUTE chunk时，排除当前域重新路由
 * - 最多重试MAX_REROUTE次，超限后CHAT域兜底
 * - REROUTE不对用户可见，只记录最终结果到messages
 *
 * 消息写入:
 * - UserMessage: 管道入口写入
 * - CHUNK: 累积到StringBuilder，不写messages
 * - 终结chunk: 拼接累积文本 → addAssistantMessage()
 */
@Slf4j
@RestController
@RequestMapping("/api/bank")
public class BankController {

    @org.springframework.beans.factory.annotation.Value("${routing.reroute.max-attempts:2}")
    private int maxRerouteAttempts;

    /** advisor 模式时 Advisor 自动拦截保存 user/assistant，无需手动写 */
    @org.springframework.beans.factory.annotation.Value("${memory.strategy.active:explicit}")
    private String memoryStrategy;

    @org.springframework.beans.factory.annotation.Value("${observability.e2e.force-error-token:}")
    private String forceErrorToken = "";

    private final DomainRouter domainRouter;
    private final DomainServiceRegistry domainServiceRegistry;
    private final MemorySessionStateStoreAdapter globalSessionStore;
    private final SseOutputAdapter sseAdapter;
    private final ObservabilityMetrics observabilityMetrics;
    private final SessionBridge sessionBridge;
    private final MetricsRegistry metricsRegistry;
    private final TurnLifecycleMetrics turnLifecycleMetrics;
    private final Set<String> keywordHandoffSessions = ConcurrentHashMap.newKeySet();
    private final Set<String> seenSessions = ConcurrentHashMap.newKeySet();

    public BankController(DomainRouter domainRouter,
                          DomainServiceRegistry domainServiceRegistry,
                          MemorySessionStateStoreAdapter globalSessionStore,
                          SseOutputAdapter sseAdapter,
                          ObservabilityMetrics observabilityMetrics,
                          SessionBridge sessionBridge,
                          MetricsRegistry metricsRegistry,
                          TurnLifecycleMetrics turnLifecycleMetrics) {
        this.domainRouter = domainRouter;
        this.domainServiceRegistry = domainServiceRegistry;
        this.globalSessionStore = globalSessionStore;
        this.sseAdapter = sseAdapter;
        this.observabilityMetrics = observabilityMetrics;
        this.sessionBridge = sessionBridge;
        this.metricsRegistry = metricsRegistry;
        this.turnLifecycleMetrics = turnLifecycleMetrics;
    }

    @PostMapping(value = "/chat", produces = {
            MediaType.TEXT_EVENT_STREAM_VALUE,
            MediaType.APPLICATION_JSON_VALUE
    })
    public Object chat(@RequestParam String sessionId,
                       @RequestBody Map<String, String> req,
                       @RequestHeader(value = "Accept", defaultValue = MediaType.APPLICATION_JSON_VALUE) String accept,
                       HttpServletResponse response) {
        String userInput = req.get("message");
        String userId = firstNonBlank(req.get("userId"), req.get("user_id"));
        String clientTurnId = firstNonBlank(req.get("turnId"), req.get("turn_id"));
        bindSpanIdentity(sessionId, userId);
        log.info("[BankController] Chat request accepted: inputChars={}",
                userInput == null ? 0 : userInput.length());

        if (userInput == null || userInput.isBlank()) {
            StreamChunk error = StreamChunk.error("Message cannot be empty");
            if (accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE)) {
                return sseAdapter.toSse(Flux.just(error), response);
            }
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            return error.toWorkflowOutput();
        }

        // 意图识别调用入口
        // 治理指标埋点(20260828): 每次接受的用户轮次计入 AGT-001/REL-016
        metricsRegistry.recordCatalogCounter("AGT-001", 1);
        metricsRegistry.recordCatalogCounter("REL-016", 1);
        recordKeywordHandoff(sessionId, userInput);

        boolean sse = accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE);
        TurnLifecycleMetrics.Transport transport = sse
                ? TurnLifecycleMetrics.Transport.SSE
                : TurnLifecycleMetrics.Transport.JSON;
        Flux<StreamChunk> pipeline;
        if (isForceErrorTurn(userInput)) {
            pipeline = turnLifecycleMetrics.instrument(
                    sessionId,
                    Flux.just(StreamChunk.error("聊天服务暂时不可用，请稍后重试")
                            .withOutcome("error", "UPSTREAM_ERROR")),
                    transport);
        } else {
            pipeline = AgentSpanScope.wrapL0(sessionId, userId, userInput,
                    () -> turnLifecycleMetrics.instrument(
                    sessionId,
                    buildChatPipeline(sessionId, userInput, userId, clientTurnId),
                            transport))
                    .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
        }

        if (accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE)) {
            return sseAdapter.toSse(pipeline, response);
        }

        // JSON 模式：必须显式预设响应类型。否则内容协商在 produces 首位命中
        // text/event-stream，WorkflowOutput 无对应 HttpMessageConverter → 500
        // (HttpMessageNotWritableException "No converter ... preset Content-Type 'null'")
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        return sseAdapter.toJson(pipeline);
    }

    private boolean isForceErrorTurn(String userInput) {
        return forceErrorToken != null
                && !forceErrorToken.isBlank()
                && forceErrorToken.equals(userInput);
    }

    private void recordKeywordHandoff(String sessionId, String userInput) {
        if (!HandoffKeyword.matches(userInput) || sessionId == null || sessionId.isBlank()) {
            return;
        }
        if (!keywordHandoffSessions.add(sessionId.trim())) {
            return;
        }
        metricsRegistry.recordCatalogCounter(
                "BUS-001", 1, "handoff_reason", "keyword", "channel", "app");
    }

    // ==================== 管道构建 ====================

    private Flux<StreamChunk> buildChatPipeline(
            String sessionId, String userInput, String userId, String clientTurnId) {
        long pipelineStartMs = System.currentTimeMillis();
        Set<String> excludedDomains = new HashSet<>();
        AtomicInteger rerouteCount = new AtomicInteger(0);

        // explicit 模式: 手动写 user/assistant; advisor 模式: Advisor 自动拦截，无需手动写
        boolean advisorMode = "advisor".equalsIgnoreCase(memoryStrategy);
        if (sessionId != null && !sessionId.isBlank() && seenSessions.add(sessionId.trim())) {
            observabilityMetrics.recordSessionCreated();
        }

        // 创建Accumulator用于积累Chunk的回复
        AtomicReference<String> currentDomainRef = new AtomicReference<>();
        AtomicReference<String> terminalOutcomeRef = new AtomicReference<>();
        AssistantAccumulator accumulator = new AssistantAccumulator(sessionId, globalSessionStore, currentDomainRef, advisorMode);

        if (!advisorMode) {
            globalSessionStore.addUserMessage(sessionId, userInput);
        }

        return dispatchWithReroute(sessionId, userInput, userId, excludedDomains, rerouteCount, currentDomainRef)
                .doOnNext(accumulator::onChunk)
                .doOnNext(chunk -> {
                    if (chunk.isTerminal() && chunk.getOutcome() != null) {
                        terminalOutcomeRef.set(chunk.getOutcome());
                    }
                })
                .doFinally(signal -> {
                    String reply = accumulator.getFullReply();
                    String intent = currentDomainRef.get() == null ? "CHAT" : currentDomainRef.get();
                    ChunkType terminal = accumulator.getLastTerminalType();
                    boolean unsupported = "UNSUPPORTED".equalsIgnoreCase(intent)
                            || (reply != null && reply.contains("功能暂不支持"));
                    boolean pending = terminal == ChunkType.INTERRUPTED
                            || terminal == ChunkType.DISAMBIGUATION;
                    boolean businessSuccess = signal != reactor.core.publisher.SignalType.CANCEL
                            && terminal == ChunkType.COMPLETE
                            && !unsupported
                            && reply != null && !reply.isBlank();
                    String reportStatus = signal == reactor.core.publisher.SignalType.CANCEL
                            ? "CANCELLED"
                            : (businessSuccess ? "COMPLETED" : (pending ? "WAITING" : "ERROR"));
                    String terminalOutcome = terminalOutcomeRef.get();
                    if (terminalOutcome == null || terminalOutcome.isBlank()) {
                        terminalOutcome = signal == reactor.core.publisher.SignalType.CANCEL
                                ? "cancelled"
                                : (businessSuccess ? "completed" : "error");
                    }
                    sessionBridge.reportSession(
                            sessionId,
                            userInput,
                            reply,
                            intent,
                            "L0→L1→L2(" + intent + ")",
                            0.0,
                            System.currentTimeMillis() - pipelineStartMs,
                            0,
                            getCurrentTraceId(),
                            reportStatus,
                            rerouteCount.get() > 0,
                            userInput,
                            userId,
                            clientTurnId);
                    if (signal == reactor.core.publisher.SignalType.CANCEL) {
                        observabilityMetrics.recordSessionAbandoned();
                        return;
                    }
                    if (businessSuccess) {
                        observabilityMetrics.recordSessionCompleted(intent, "completed");
                        observabilityMetrics.recordBusinessSuccess();
                    } else if (!pending) {
                        observabilityMetrics.recordBusinessFail();
                    }
                });
    }

    private Flux<StreamChunk> dispatchWithReroute(String sessionId, String userInput, String userId,
                                                   Set<String> excludedDomains,
                                                   AtomicInteger rerouteCount,
                                                   AtomicReference<String> currentDomainRef) {
        DomainRouter.DomainResult domainResult = routeAndCommitL0(
                sessionId, userId, userInput, excludedDomains);
        String currentDomain = domainResult.domain();
        currentDomainRef.set(currentDomain);

        log.info("[BankController] L0 domain: {}, unsupportedFeature: {}, excluded: {}, rerouteCount: {}",
                currentDomain, domainResult.unsupportedFeature(), excludedDomains, rerouteCount.get());

        if (excludedDomains.contains(currentDomain)) {
            rerouteCount.incrementAndGet();
            AgentSpanContext.annotateEnvelope("routing.reroute_count", String.valueOf(rerouteCount.get()));
            observabilityMetrics.recordReroute(currentDomain);
            log.warn("[BankController] L0 routed to excluded domain={}, counting as failed attempt ({}/{})",
                    currentDomain, rerouteCount.get(), maxRerouteAttempts);
            if (rerouteCount.get() >= maxRerouteAttempts) {
                return Flux.just(StreamChunk.complete(null, "抱歉，暂时无法识别您的请求，请换个方式描述。")
                        .withOutcome("fallback", "REROUTE_EXHAUSTED"));
            }
            return dispatchWithReroute(sessionId, userInput, userId, excludedDomains, rerouteCount, currentDomainRef);
        }

        Flux<StreamChunk> resultFlux = dispatchToDomain(domainResult, sessionId, userInput);

        return resultFlux.flatMap(chunk -> {
            if (chunk.getType() != ChunkType.REROUTE) {
                return Flux.just(chunk);
            }
            excludedDomains.add(currentDomain);
            rerouteCount.incrementAndGet();
            AgentSpanContext.annotateEnvelope("routing.reroute_count", String.valueOf(rerouteCount.get()));
            observabilityMetrics.recordReroute(currentDomain);
            log.info("[BankController] REROUTE #{}: domain={} excluded, rerouteIntent={}, rerouteHint={}, excluded={}",
                    rerouteCount.get(), currentDomain, chunk.getRerouteIntent(), chunk.getRerouteHint(), excludedDomains);
            if (rerouteCount.get() >= maxRerouteAttempts) {
                return Flux.just(StreamChunk.complete(null, "抱歉，暂时无法识别您的请求，请换个方式描述。")
                        .withOutcome("fallback", "REROUTE_EXHAUSTED"));
            }
            return dispatchWithReroute(sessionId, userInput, userId, excludedDomains, rerouteCount, currentDomainRef);
        });
    }

    /**
     * Open (or reuse) L0-DomainRouter, run DomainRouter, then end the span immediately.
     * Duration is routing time, not the whole HTTP turn. Reroute opens a new L0.
     */
    private DomainRouter.DomainResult routeAndCommitL0(String sessionId, String userId, String userInput,
                                                       Set<String> excludedDomains) {
        AgentSpanContext l0 = AgentSpanContext.get();
        if (l0 == null || !l0.isRecordingRouter("DomainRouter")) {
            l0 = AgentSpanContext.openRouterSpan("L0", "DomainRouter", sessionId, userId, userInput);
        }
        DomainRouter.DomainResult domainResult = domainRouter.route(sessionId, userInput, excludedDomains);
        l0.commitIntent(domainResult.domain(), Map.of("routing.mode", routingModeOf(domainResult)));
        return domainResult;
    }

    private static String routingModeOf(DomainRouter.DomainResult result) {
        String raw = result == null ? null : result.rawResponse();
        if (raw == null || raw.isBlank()) {
            return "unknown";
        }
        if (raw.startsWith("DETERMINISTIC:keyword")) {
            return "deterministic";
        }
        if (raw.startsWith("DETERMINISTIC:short_answer")) {
            return "short_answer";
        }
        if (raw.startsWith("DETERMINISTIC:slot_fill")) {
            return "slot_fill";
        }
        if (raw.startsWith("LLM:coerced_from_orchestration")) {
            return "llm_coerced";
        }
        if (raw.startsWith("ORCHESTRATION:")) {
            return "orch_active";
        }
        return "llm_fallback";
    }

    // ==================== 领域分发 ====================

    private Flux<StreamChunk> dispatchToDomain(DomainRouter.DomainResult domainResult,
                                                String sessionId, String userInput) {
        if (domainResult.isUnsupported()) {
            String feature = domainResult.unsupportedFeature() != null
                    ? domainResult.unsupportedFeature() : "该";
            return Flux.just(StreamChunk.complete(null, feature + "功能暂不支持")
                    .withOutcome("fallback", "DEPENDENCY_UNAVAILABLE"));
        }

        DomainHandler handler = domainServiceRegistry.getHandler(domainResult.domain());
        if (handler != null) {
            Flux<StreamChunk> handled = handler.handle(sessionId, userInput);
            return handled.map(chunk -> classifyTerminal(domainResult.domain(), chunk));
        }

        log.warn("[BankController] No handler registered for domain: {}, falling back to CHAT", domainResult.domain());
        DomainHandler chatHandler = domainServiceRegistry.getHandler("CHAT");
        if (chatHandler != null) {
            return chatHandler.handle(sessionId, userInput)
                    .map(chunk -> classifyTerminal("CHAT", chunk));
        }

        return Flux.just(StreamChunk.complete(null, "功能暂不支持")
                .withOutcome("fallback", "DEPENDENCY_UNAVAILABLE"));
    }

    private static StreamChunk classifyTerminal(String domain, StreamChunk chunk) {
        if (chunk == null || !chunk.isTerminal()) {
            return chunk;
        }
        if (chunk.getType() == ChunkType.ERROR) {
            String reason = chunk.getOutcomeReason() == null || chunk.getOutcomeReason().isBlank()
                    ? "UPSTREAM_ERROR"
                    : chunk.getOutcomeReason();
            return chunk.withOutcome("error", reason);
        }
        if (chunk.getOutcome() != null && !chunk.getOutcome().isBlank()) {
            return chunk;
        }
        return "CHAT".equalsIgnoreCase(domain)
                ? chunk.withOutcome("chitchat")
                : chunk.withOutcome("completed");
    }

    private void bindSpanIdentity(String sessionId, String userId) {
        Span span = Span.current();
        if (sessionId != null && !sessionId.isBlank()) {
            span.setAttribute("session.id", sessionId.trim());
        }
        if (userId != null && !userId.isBlank()) {
            span.setAttribute("user.id", userId.trim());
        }
    }

    private static String firstNonBlank(String left, String right) {
        if (left != null && !left.isBlank()) {
            return left.trim();
        }
        if (right != null && !right.isBlank()) {
            return right.trim();
        }
        return null;
    }

    /** Get the current trace id without exposing prompt/response content. */
    private String getCurrentTraceId() {
        Span span = Span.current();
        return span.getSpanContext().isValid() ? span.getSpanContext().getTraceId() : "";
    }

    // ==================== 会话管理 ====================

    @GetMapping("/state")
    public Map<String, Object> getState(@RequestParam String sessionId) {
        Map<String, Object> state = new java.util.LinkedHashMap<>();
        state.put("sessionId", sessionId);
        for (Map.Entry<String, DomainHandler> entry : domainServiceRegistry.getDomainNames()
                .stream().collect(java.util.stream.Collectors.toMap(d -> d, d -> domainServiceRegistry.getHandler(d))).entrySet()) {
            DomainHandler handler = entry.getValue();
            if (handler instanceof com.mobileagent.app.domain.AbstractDomainService ads) {
                state.put(entry.getKey().toLowerCase(), ads.getSessionStateDescription(sessionId));
            }
        }
        return state;
    }

    @DeleteMapping("/session")
    public Map<String, String> clearSession(@RequestParam String sessionId) {
        for (String domain : domainServiceRegistry.getDomainNames()) {
            DomainHandler handler = domainServiceRegistry.getHandler(domain);
            if (handler instanceof com.mobileagent.app.domain.AbstractDomainService ads) {
                ads.clearSession(sessionId);
            }
        }
        domainRouter.clearLastDomain(sessionId);
        globalSessionStore.clearSession(sessionId);
        if (sessionId != null && seenSessions.remove(sessionId)) {
            observabilityMetrics.recordSessionClosed();
        }
        return Map.of("status", "cleared", "sessionId", sessionId);
    }

    // ==================== 流式助手消息累积器 ====================

    /**
     * 流式助手消息累积器
     *
     * 累积 CHUNK → 终结 chunk 时写入 messages
     * advisor 模式下跳过手动写 assistant（由 Advisor 自动拦截）
     */
    public static class AssistantAccumulator {
        private final String sessionId;
        private final MemorySessionStateStoreAdapter sessionStore;
        private final AtomicReference<String> domainRef;
        private final boolean advisorMode;
        private final StringBuilder accumulator = new StringBuilder();
        private String lastTerminalReply;
        private ChunkType lastTerminalType;

        public AssistantAccumulator(String sessionId, MemorySessionStateStoreAdapter sessionStore,
                                     AtomicReference<String> domainRef, boolean advisorMode) {
            this.sessionId = sessionId;
            this.sessionStore = sessionStore;
            this.domainRef = domainRef;
            this.advisorMode = advisorMode;
        }

        public void onChunk(StreamChunk chunk) {
            if (chunk.getType() == ChunkType.CHUNK) {
                accumulator.append(chunk.getContent());
            }
            if (chunk.isTerminal() && chunk.getType() != ChunkType.REROUTE) {
                lastTerminalType = chunk.getType();
                String fullReply = accumulator.length() > 0
                        ? accumulator.toString()
                        : chunk.getReplyContent();
                if (fullReply != null && !fullReply.isEmpty()) {
                    if (!advisorMode) {
                        sessionStore.addAssistantMessage(sessionId, fullReply);
                    }
                    if (accumulator.length() == 0) {
                        lastTerminalReply = fullReply;
                    }
                }
            }
        }

        public String getFullReply() {
            if (accumulator.length() > 0) {
                return accumulator.toString();
            }
            return lastTerminalReply == null ? "" : lastTerminalReply;
        }

        public ChunkType getLastTerminalType() {
            return lastTerminalType;
        }
    }
}
