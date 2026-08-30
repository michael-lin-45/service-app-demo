package com.mobileagent.app.controller;

import com.mobileagent.app.data.ChunkType;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.domain.DomainHandler;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.infrastructure.SseOutputAdapter;
import com.mobileagent.app.observability.ObservabilityMetrics;
import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.observability.SessionBridge;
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

    private final DomainRouter domainRouter;
    private final DomainServiceRegistry domainServiceRegistry;
    private final MemorySessionStateStoreAdapter globalSessionStore;
    private final SseOutputAdapter sseAdapter;
    private final ObservabilityMetrics observabilityMetrics;
    private final SessionBridge sessionBridge;
    private final MetricsRegistry metricsRegistry;

    public BankController(DomainRouter domainRouter,
                          DomainServiceRegistry domainServiceRegistry,
                          MemorySessionStateStoreAdapter globalSessionStore,
                          SseOutputAdapter sseAdapter,
                          ObservabilityMetrics observabilityMetrics,
                          SessionBridge sessionBridge,
                          MetricsRegistry metricsRegistry) {
        this.domainRouter = domainRouter;
        this.domainServiceRegistry = domainServiceRegistry;
        this.globalSessionStore = globalSessionStore;
        this.sseAdapter = sseAdapter;
        this.observabilityMetrics = observabilityMetrics;
        this.sessionBridge = sessionBridge;
        this.metricsRegistry = metricsRegistry;
    }

    /** 治理指标埋点(20260828): 活跃轮次计数（RUN-017 并发 gauge 的状态源） */
    private final java.util.concurrent.atomic.AtomicLong activeTurns = new java.util.concurrent.atomic.AtomicLong();

    @PostMapping(value = "/chat", produces = {
            MediaType.TEXT_EVENT_STREAM_VALUE,
            MediaType.APPLICATION_JSON_VALUE
    })
    public Object chat(@RequestParam String sessionId,
                       @RequestBody Map<String, String> req,
                       @RequestHeader(value = "Accept", defaultValue = MediaType.APPLICATION_JSON_VALUE) String accept,
                       HttpServletResponse response) {
        String userInput = req.get("message");
        log.info("[BankController] Chat request accepted: inputChars={}",
                userInput == null ? 0 : userInput.length());

        if (userInput == null || userInput.isBlank()) {
            StreamChunk error = StreamChunk.error("Message cannot be empty");
            if (accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE)) {
                return sseAdapter.toSse(Flux.just(error), response);
            }
            return error.toWorkflowOutput();
        }

        // 意图识别调用入口
        // 治理指标埋点(20260828): 每次接受的用户轮次计入 AGT-001/REL-016
        metricsRegistry.recordCatalogCounter("AGT-001", 1);
        metricsRegistry.recordCatalogCounter("REL-016", 1);
        long catalogTurnStartMs = System.currentTimeMillis();

        Flux<StreamChunk> pipeline = buildChatPipeline(sessionId, userInput);
        // 治理指标埋点: RUN-003 首个可见内容块的服务端耗时（首个 chunk 一次性记录）
        java.util.concurrent.atomic.AtomicBoolean firstChunkSeen = new java.util.concurrent.atomic.AtomicBoolean(false);
        pipeline = pipeline.doOnNext(chunk -> {
            if (firstChunkSeen.compareAndSet(false, true)) {
                metricsRegistry.recordCatalogDuration("RUN-003",
                        System.currentTimeMillis() - catalogTurnStartMs);
            }
        });

        if (accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE)) {
            return sseAdapter.toSse(pipeline, response);
        }

        // JSON 模式：必须显式预设响应类型。否则内容协商在 produces 首位命中
        // text/event-stream，WorkflowOutput 无对应 HttpMessageConverter → 500
        // (HttpMessageNotWritableException "No converter ... preset Content-Type 'null'")
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        // 治理指标埋点: RUN-017 并发轮次 gauge
        activeTurns.incrementAndGet();
        metricsRegistry.setCatalogGauge("RUN-017", activeTurns.get());
        long catalogTurnElapsed;
        Object output;
        try {
            output = sseAdapter.toJson(pipeline);
        } finally {
            long current = activeTurns.decrementAndGet();
            metricsRegistry.setCatalogGauge("RUN-017", current);
            // 治理指标埋点: 轮次服务端/客户端耗时（JSON 分支阻塞结束后可测）
            catalogTurnElapsed = System.currentTimeMillis() - catalogTurnStartMs;
            metricsRegistry.recordCatalogDuration("RUN-002", catalogTurnElapsed);
            metricsRegistry.recordCatalogDuration("RUN-001", catalogTurnElapsed);
            // RUN-025: 文本轮耗时（当前无多模态流量，文本轮 == 全量轮）
            metricsRegistry.recordCatalogDuration("RUN-025", catalogTurnElapsed);
        }
        // BUS-002: 纯闲聊/兜底会话计数（未进入业务域的 CHAT 轮次）
        if (output instanceof com.mobileagent.app.data.WorkflowOutput wo
                && "CHAT".equalsIgnoreCase(wo.getIntent())) {
            metricsRegistry.recordCatalogCounter("BUS-002", 1);
        }
        // AGT-016/017: SKILL 类意图的执行计数与耗时（skill 直答型轮次）
        if (output instanceof com.mobileagent.app.data.WorkflowOutput wo2
                && wo2.getIntent() != null
                && SKILL_INTENTS.contains(wo2.getIntent().toUpperCase())) {
            metricsRegistry.recordCatalogCounter("AGT-016", 1);
            metricsRegistry.recordCatalogDuration("AGT-017", catalogTurnElapsed);
        }
        return output;
    }

    /** SKILL 型意图集合（skill 直答轮次，AGT-016/017 的判定口径） */
    private static final java.util.Set<String> SKILL_INTENTS = java.util.Set.of(
            "WEALTH_MARKET_INSIGHT", "WEALTH_PLANNING_REPORT",
            "ACCOUNT_ASSET_ANALYSIS", "CLARIFY_PENDING");

    // ==================== 管道构建 ====================

    private Flux<StreamChunk> buildChatPipeline(String sessionId, String userInput) {
        long pipelineStartMs = System.currentTimeMillis();
        Set<String> excludedDomains = new HashSet<>();
        AtomicInteger rerouteCount = new AtomicInteger(0);

        // explicit 模式: 手动写 user/assistant; advisor 模式: Advisor 自动拦截，无需手动写
        boolean advisorMode = "advisor".equalsIgnoreCase(memoryStrategy);
        observabilityMetrics.recordSessionCreated();

        // 创建Accumulator用于积累Chunk的回复
        AtomicReference<String> currentDomainRef = new AtomicReference<>();
        AssistantAccumulator accumulator = new AssistantAccumulator(sessionId, globalSessionStore, currentDomainRef, advisorMode);

        if (!advisorMode) {
            globalSessionStore.addUserMessage(sessionId, userInput);
        }

        return dispatchWithReroute(sessionId, userInput, excludedDomains, rerouteCount, currentDomainRef)
                .doOnNext(accumulator::onChunk)
                .doOnTerminate(() -> {
                    String reply = accumulator.getFullReply();
                    boolean completed = reply != null && !reply.isBlank();
                    String intent = currentDomainRef.get() == null ? "CHAT" : currentDomainRef.get();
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
                            completed ? "COMPLETED" : "ERROR",
                            rerouteCount.get() > 0,
                            userInput);
                    if (completed) {
                        observabilityMetrics.recordSessionCompleted(intent, "completed");
                        observabilityMetrics.recordBusinessSuccess();
                    } else {
                        observabilityMetrics.recordSessionAbandoned();
                        observabilityMetrics.recordBusinessFail();
                    }
                });
    }

    private Flux<StreamChunk> dispatchWithReroute(String sessionId, String userInput,
                                                   Set<String> excludedDomains,
                                                   AtomicInteger rerouteCount,
                                                   AtomicReference<String> currentDomainRef) {
        // L0层意图路由
        DomainRouter.DomainResult domainResult = domainRouter.route(sessionId, userInput, excludedDomains);
        String currentDomain = domainResult.domain();
        currentDomainRef.set(currentDomain);

        log.info("[BankController] L0 domain: {}, unsupportedFeature: {}, excluded: {}, rerouteCount: {}",
                currentDomain, domainResult.unsupportedFeature(), excludedDomains, rerouteCount.get());

        if (excludedDomains.contains(currentDomain)) {
            rerouteCount.incrementAndGet();
            observabilityMetrics.recordReroute(currentDomain);
            log.warn("[BankController] L0 routed to excluded domain={}, counting as failed attempt ({}/{})",
                    currentDomain, rerouteCount.get(), maxRerouteAttempts);
            if (rerouteCount.get() >= maxRerouteAttempts) {
                return Flux.just(StreamChunk.complete(null, "抱歉，暂时无法识别您的请求，请换个方式描述。"));
            }
            return dispatchWithReroute(sessionId, userInput, excludedDomains, rerouteCount, currentDomainRef);
        }

        Flux<StreamChunk> resultFlux = dispatchToDomain(domainResult, sessionId, userInput);

        return resultFlux.flatMap(chunk -> {
            if (chunk.getType() != ChunkType.REROUTE) {
                return Flux.just(chunk);
            }
            excludedDomains.add(currentDomain);
            rerouteCount.incrementAndGet();
            observabilityMetrics.recordReroute(currentDomain);
            log.info("[BankController] REROUTE #{}: domain={} excluded, rerouteIntent={}, rerouteHint={}, excluded={}",
                    rerouteCount.get(), currentDomain, chunk.getRerouteIntent(), chunk.getRerouteHint(), excludedDomains);
            if (rerouteCount.get() >= maxRerouteAttempts) {
                return Flux.just(StreamChunk.complete(null, "抱歉，暂时无法识别您的请求，请换个方式描述。"));
            }
            return dispatchWithReroute(sessionId, userInput, excludedDomains, rerouteCount, currentDomainRef);
        });
    }

    // ==================== 领域分发 ====================

    private Flux<StreamChunk> dispatchToDomain(DomainRouter.DomainResult domainResult,
                                                String sessionId, String userInput) {
        if (domainResult.isUnsupported()) {
            String feature = domainResult.unsupportedFeature() != null
                    ? domainResult.unsupportedFeature() : "该";
            return Flux.just(StreamChunk.complete(null, feature + "功能暂不支持"));
        }

        DomainHandler handler = domainServiceRegistry.getHandler(domainResult.domain());
        if (handler != null) {
            return handler.handle(sessionId, userInput);
        }

        log.warn("[BankController] No handler registered for domain: {}, falling back to CHAT", domainResult.domain());
        DomainHandler chatHandler = domainServiceRegistry.getHandler("CHAT");
        if (chatHandler != null) {
            return chatHandler.handle(sessionId, userInput);
        }

        return Flux.just(StreamChunk.complete(null, "功能暂不支持"));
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
    }
}
