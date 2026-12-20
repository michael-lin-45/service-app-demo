package com.mobileagent.app.controller;

import com.mobilebank.cohort.NativeTurnRoster;

import com.mobileagent.app.data.ChunkType;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.domain.DomainHandler;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.infrastructure.SseOutputAdapter;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.observability.AgentSpanScope;
import com.mobileagent.app.observability.AnswerPresentedPublisher;
import com.mobileagent.app.observability.BankTurnIdentity;
import com.mobileagent.app.observability.BankTurnLog;
import com.mobileagent.app.observability.ClientTimingIssuer;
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
import java.util.concurrent.atomic.AtomicBoolean;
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

    @org.springframework.beans.factory.annotation.Value("${orchestration.global.timeout-seconds:300}")
    private int turnTimeoutSeconds = 300;

    private final DomainRouter domainRouter;
    private final DomainServiceRegistry domainServiceRegistry;
    private final MemorySessionStateStoreAdapter globalSessionStore;
    private final SseOutputAdapter sseAdapter;
    private final ObservabilityMetrics observabilityMetrics;
    private final SessionBridge sessionBridge;
    private final MetricsRegistry metricsRegistry;
    private final TurnLifecycleMetrics turnLifecycleMetrics;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private NativeTurnRoster nativeTurnRoster;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AnswerPresentedPublisher answerPresentedPublisher;
    private final Set<String> seenSessions = ConcurrentHashMap.newKeySet();
    private final ClientTimingIssuer clientTimingIssuer =
            ClientTimingIssuer.fromEnvironment("mbank-demo", "mobile-ai-bank-agent");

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

    public Object chat(String sessionId, Map<String, String> req, String accept, HttpServletResponse response) {
        return chat(sessionId, new java.util.LinkedHashMap<String, Object>(req), accept, null, response);
    }

    @PostMapping(value = "/page-views", consumes = MediaType.APPLICATION_JSON_VALUE)
    public java.util.concurrent.CompletableFuture<org.springframework.http.ResponseEntity<Void>> pageView(
            @RequestBody AnswerPresentedPublisher.PageView visit) {
        if (answerPresentedPublisher == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(
                    org.springframework.http.ResponseEntity.status(503).build());
        }
        return answerPresentedPublisher.publishPageView(visit).thenApply(accepted -> accepted
                ? org.springframework.http.ResponseEntity.noContent().build()
                : org.springframework.http.ResponseEntity.status(503).build());
    }

    @PostMapping(value = "/chat", produces = {
            MediaType.TEXT_EVENT_STREAM_VALUE,
            MediaType.APPLICATION_JSON_VALUE
    })
    public Object chat(@RequestParam String sessionId,
                       @RequestBody Map<String, Object> req,
                       @RequestHeader(value = "Accept", defaultValue = MediaType.APPLICATION_JSON_VALUE) String accept,
                       @RequestHeader(value = "Accept-Language", required = false) String acceptLanguage,
                       HttpServletResponse response) {
        String userInput = field(req, "message");
        String userId = firstNonBlank(field(req, "userId"), field(req, "user_id"));
        String clientTurnId = firstNonBlank(field(req, "turnId"), field(req, "turn_id"));
        String suggestionId = field(req, "suggestionId");
        String exposureId = field(req, "exposureId");
        String turnLocale = com.mobileagent.app.i18n.LocaleResolver.resolve(
                field(req, "locale"),
                globalSessionStore.getPreferredLocale(sessionId),
                acceptLanguage);
        if (com.mobileagent.app.i18n.AppLocale.canonicalize(field(req, "locale")) != null) {
            globalSessionStore.setPreferredLocale(sessionId, turnLocale);
        }
        String productCode = firstNonBlank(field(req, "code"), null);
        java.util.List<String> productCodes = productCodesOf(req);
        String attemptId = java.util.UUID.randomUUID().toString();
        String turnId = clientTurnId != null ? clientTurnId : attemptId;
        Span requestSpan = Span.current();
        com.mobileagent.app.i18n.TurnContext.Frozen frozen =
                new com.mobileagent.app.i18n.TurnContext.Frozen(attemptId, turnLocale, productCode,
                        productCodes, null, sessionBridge.captureProductReceipt(attemptId),
                        sessionBridge.captureTransferReceipt(attemptId));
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
        NativeTurnRoster.Ticket admitted = nativeTurnRoster == null
                ? NativeTurnRoster.DISABLED : nativeTurnRoster.admitted(sessionId, attemptId);
        metricsRegistry.recordCatalogCounter("AGT-001", 1);
        metricsRegistry.recordCatalogCounter("REL-016", 1);
        metricsRegistry.recordCatalogCounter("USG-003", 1, "modality", "text", "channel", "app");
        recordKeywordHandoff(userInput);

        boolean sse = accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE);
        TurnLifecycleMetrics.Transport transport = sse
                ? TurnLifecycleMetrics.Transport.SSE
                : TurnLifecycleMetrics.Transport.JSON;
        Flux<StreamChunk> pipeline;
        if (isForceErrorTurn(userInput)) {
            pipeline = turnLifecycleMetrics.instrument(
                    sessionId,
                    Flux.just(StreamChunk.error(com.mobileagent.app.i18n.Messages.get("error.chat.unavailable", turnLocale))
                            .withOutcome("error", "UPSTREAM_ERROR")),
                    transport, admitted);
        } else {
            pipeline = AgentSpanScope.wrapL0(sessionId, userId, userInput, frozen,
                    () -> turnLifecycleMetrics.instrument(
                    sessionId,
                    Flux.defer(() -> buildChatPipeline(sessionId, userInput, userId, turnId,
                            attemptId, requestSpan, suggestionId, exposureId)),
                            transport, admitted))
                    .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
        }

        pipeline = pipeline.doOnCancel(frozen.cancellation()::cancel)
                .doFinally(signal -> {
                    // Covers cancellation before the scheduled service pipeline subscribes.
                    if (signal == reactor.core.publisher.SignalType.CANCEL) {
                        admitted.finish(NativeTurnRoster.Outcome.CANCELLED);
                    } else if (signal == reactor.core.publisher.SignalType.ON_ERROR) {
                        admitted.finish(NativeTurnRoster.Outcome.FAILURE);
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
        return sseAdapter.toJson(pipeline);
    }

    private boolean isForceErrorTurn(String userInput) {
        return forceErrorToken != null
                && !forceErrorToken.isBlank()
                && forceErrorToken.equals(userInput);
    }

    private void recordKeywordHandoff(String userInput) {
        if (!HandoffKeyword.matches(userInput)) {
            return;
        }
        metricsRegistry.recordCatalogCounter(
                "BUS-001", 1, "handoff_reason", "keyword", "channel", "app");
    }

    @PostMapping(value = "/suggestion-impressions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public java.util.concurrent.CompletableFuture<org.springframework.http.ResponseEntity<Void>> suggestionImpression(
            @RequestBody AnswerPresentedPublisher.SuggestionImpression impression) {
        if (answerPresentedPublisher == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(org.springframework.http.ResponseEntity.status(503).build());
        }
        return answerPresentedPublisher.publishSuggestionImpression(impression).thenApply(accepted -> accepted
                ? org.springframework.http.ResponseEntity.noContent().build()
                : org.springframework.http.ResponseEntity.status(503).build());
    }

    @PostMapping(value = "/session-interruptions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public java.util.concurrent.CompletableFuture<org.springframework.http.ResponseEntity<Void>> sessionInterruption(
            @RequestBody AnswerPresentedPublisher.SessionInterruption interruption) {
        if (answerPresentedPublisher == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(org.springframework.http.ResponseEntity.status(503).build());
        }
        return answerPresentedPublisher.publishSessionInterruption(interruption).thenApply(accepted -> accepted
                ? org.springframework.http.ResponseEntity.noContent().build()
                : org.springframework.http.ResponseEntity.status(503).build());
    }

    // ==================== 管道构建 ====================

    private Flux<StreamChunk> buildChatPipeline(
            String sessionId, String userInput, String userId, String turnId,
            String attemptId, Span requestSpan, String suggestionId, String exposureId) {
        Span activeSpan = Span.current();
        String requestTraceId = traceIdOf(requestSpan);
        String activeTraceId = traceIdOf(activeSpan);
        String attemptTraceId = requestTraceId.isBlank() ? activeTraceId : requestTraceId;
        Span turnSpan = requestTraceId.isBlank() ? activeSpan : requestSpan;
        final var wireIdentity = sessionBridge.freezeAcceptedTurn(sessionId, turnId, attemptTraceId, activeTraceId);
        var admittedQuestion = answerPresentedPublisher == null
                ? java.util.concurrent.CompletableFuture.completedFuture(false)
                : answerPresentedPublisher.publishAcceptedQuestion(wireIdentity, userId, suggestionId, exposureId);
        final var productIssuer = com.mobileagent.app.observability.ProductInteractionIssuer.fromEnvironment(
                "mbank-demo", "mobile-ai-bank-agent");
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
        AtomicReference<String> terminalReasonRef = new AtomicReference<>();
        AtomicReference<Map<String, Object>> terminalProductEvidence = new AtomicReference<>();
        AtomicBoolean terminalTransferSuccess = new AtomicBoolean();
        AssistantAccumulator accumulator = new AssistantAccumulator(sessionId, globalSessionStore, currentDomainRef, advisorMode);

        if (!advisorMode) {
            globalSessionStore.addUserMessage(sessionId, userInput);
        }

        var frozen = com.mobileagent.app.i18n.TurnContext.boundExecution();
        String locale = frozen == null ? com.mobileagent.app.i18n.AppLocale.ZH : frozen.locale();
        return com.mobileagent.app.execution.TurnDeadline.apply(
                    Flux.defer(() -> dispatchWithReroute(sessionId, userInput, userId, excludedDomains, rerouteCount, currentDomainRef)),
                    frozen, java.time.Duration.ofSeconds(turnTimeoutSeconds))
                .onErrorResume(failure -> {
                    var abort = com.mobileagent.app.execution.TurnAbortException.find(failure);
                    var reason = frozen != null && frozen.cancellation().reason() != null
                            ? frozen.cancellation().reason() : (abort == null ? null : abort.reason());
                    if (reason == com.mobileagent.app.execution.CancellationToken.Reason.TIMEOUT) {
                        return Flux.just(StreamChunk.error(com.mobileagent.app.i18n.Messages.get("error.chat.timeout", locale))
                                .withOutcome("error", "TIMEOUT"));
                    }
                    if (reason == com.mobileagent.app.execution.CancellationToken.Reason.FAILURE) {
                        return Flux.just(StreamChunk.error(com.mobileagent.app.i18n.Messages.get("error.chat.unavailable", locale))
                                .withOutcome("error", "UPSTREAM_ERROR"));
                    }
                    com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(failure);
                    if (frozen != null) frozen.cancellation().abort(com.mobileagent.app.execution.CancellationToken.Reason.FAILURE);
                    return Flux.just(StreamChunk.error(com.mobileagent.app.i18n.Messages.get("error.chat.unavailable", locale))
                            .withOutcome("error", "UPSTREAM_ERROR"));
                })
                .map(chunk -> {
                    var bound = attachClientTiming(chunk.withBankTurnIdentity(wireIdentity),
                            clientTimingIssuer, wireIdentity);
                    return productIssuer == null || bound.getCards() == null ? bound
                            : bound.toBuilder().cards(productIssuer.attach(bound.getCards(),
                                    wireIdentity.sessionId(), wireIdentity.turnId(), bound.getIntent(), userId)).build();
                })
                .doOnNext(accumulator::onChunk)
                .doOnNext(chunk -> {
                    if (frozen != null && frozen.productReceipt() != null && chunk.isTerminal()) {
                        terminalProductEvidence.set(productReceiptEvidence(chunk));
                    }
                    if (frozen != null && frozen.transferReceipt() != null && chunk.isTerminal()) {
                        terminalTransferSuccess.set(transferReceiptTerminal(chunk));
                    }
                    if (chunk.isTerminal() && chunk.getOutcome() != null) {
                        terminalOutcomeRef.set(chunk.getOutcome());
                        terminalReasonRef.set(chunk.getOutcomeReason());
                    }
                })
                .doFinally(signal -> {
                    BankTurnLog.observed(turnSpan, wireIdentity);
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
                    if (businessSuccess && answerPresentedPublisher != null) {
                        answerPresentedPublisher.publish(wireIdentity, intent, userId);
                    }
                    String terminalOutcome = terminalOutcomeRef.get();
                    if (terminalOutcome == null || terminalOutcome.isBlank()) {
                        terminalOutcome = signal == reactor.core.publisher.SignalType.CANCEL
                                ? "cancelled"
                                : (businessSuccess ? "completed" : "error");
                    }
                    if (!pending && signal != reactor.core.publisher.SignalType.CANCEL) {
                        String result = unsupported ? "fallback"
                                : businessSuccess && "CHAT".equalsIgnoreCase(intent) && "completed".equals(terminalOutcome)
                                        ? "chitchat" : terminalOutcome;
                        String reason = unsupported ? "OUT_OF_SCOPE" : terminalReasonRef.get();
                        admittedQuestion.thenAccept(admitted -> {
                            // 业务终态（含 chitchat/fallback 语义）仍由这里写；技术闭合三元组由
                            // AnswerPresentedPublisher#publishSettledTurn 另写一行，且平台业务口径
                            // （BUS-002/003、QLT-027）按 source='settled-turn-push' 显式排除，
                            // 因此同一轮不会在任何分母里被计两次。
                            if (admitted) answerPresentedPublisher.publishTerminalOutcome(wireIdentity, userId, result, reason);
                        });
                    }
                    // INTERRUPTED / DISAMBIGUATION 的提问只存在于终结 chunk，累积器仅拿到正文；
                    // 上报会话时把提问补回（仅影响会话上报内容，不改变 SSE 输出）。
                    String terminalQuestion = accumulator.getTerminalQuestion();
                    if (pending && terminalQuestion != null && !terminalQuestion.isBlank()
                            && reply != null && !reply.contains(terminalQuestion)) {
                        reply = reply.isBlank() ? terminalQuestion : reply + "\n\n" + terminalQuestion;
                    }
                    boolean confirmedTerminal = frozen != null
                            && signal == reactor.core.publisher.SignalType.ON_COMPLETE && businessSuccess
                            && !frozen.cancellation().isCancelled() && rerouteCount.get() == 0;
                    var receipt = confirmedTerminal && frozen.productReceipt() != null
                            ? frozen.productReceipt().forTerminal(attemptId, terminalProductEvidence.get()) : null;
                    var transferReceipt = confirmedTerminal && terminalTransferSuccess.get()
                            && frozen.transferReceipt() != null
                            ? frozen.transferReceipt().forTerminal(attemptId) : null;
                    String agentPath = "L0→L1→L2(" + intent + ")";
                    long durationMs = System.currentTimeMillis() - pipelineStartMs;
                    boolean rerouted = rerouteCount.get() > 0;
                    if (transferReceipt != null) {
                        sessionBridge.reportFrozenTransferSession(wireIdentity, userInput, reply, intent, agentPath,
                                0.0, durationMs, 0, reportStatus, rerouted, userId, attemptId, transferReceipt);
                    } else if (receipt == null) {
                        sessionBridge.reportFrozenSession(wireIdentity, userInput, reply, intent, agentPath,
                                0.0, durationMs, 0, reportStatus, rerouted, userInput, userId, attemptId);
                    } else {
                        sessionBridge.reportFrozenSession(wireIdentity, userInput, reply, intent, agentPath,
                                0.0, durationMs, 0, reportStatus, rerouted, userInput, userId, attemptId, receipt);
                    }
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

    static boolean transferReceiptTerminal(StreamChunk chunk) {
        return chunk.getType() == ChunkType.COMPLETE
                && (chunk.getOutcome() == null || "completed".equals(chunk.getOutcome()))
                && "TRANSFER".equals(chunk.getBusinessType()) && "SUCCESS".equals(chunk.getBusinessResultCode());
    }

    static Map<String, Object> productReceiptEvidence(StreamChunk chunk) {
        return chunk.getType() == ChunkType.COMPLETE && "WEALTH_INTERPRET".equals(chunk.getIntent())
                && (chunk.getOutcome() == null || "completed".equals(chunk.getOutcome()))
                ? chunk.getKnowledgeEvidence() : null;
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

    static StreamChunk attachClientTiming(StreamChunk chunk, ClientTimingIssuer issuer, BankTurnIdentity turn) {
        String outcome = chunk.getOutcome();
        if (chunk.getType() != ChunkType.COMPLETE || !turn.hasAcceptedKeys()
                || !("completed".equals(outcome) || "chitchat".equals(outcome))) {
            return chunk;
        }
        String binding = issuer.issue(turn.sessionId(), turn.turnId(), turn.wireTraceId());
        return binding == null ? chunk : chunk.toBuilder().clientTimingBinding(binding).build();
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

    /** 读取请求体里的标量字段；数组/对象不入 String。 */
    private static String field(Map<String, Object> req, String key) {
        Object value = req.get(key);
        return value instanceof String s ? s : null;
    }

    /**
     * 结构化产品代码列表契约：优先读数组 {@code productCodes}，兼容单值 {@code productCode}。
     * 代码不参与翻译，只作为产品身份。
     */
    private static java.util.List<String> productCodesOf(Map<String, Object> req) {
        java.util.List<String> codes = new java.util.ArrayList<>();
        Object raw = req.get("productCodes");
        if (raw instanceof java.util.Collection<?> collection) {
            for (Object item : collection) {
                if (item instanceof String s && !s.isBlank()) {
                    codes.add(s.trim());
                }
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String part : s.split(",")) {
                if (!part.isBlank()) {
                    codes.add(part.trim());
                }
            }
        }
        String single = firstNonBlank(field(req, "productCode"), field(req, "code"));
        if (codes.isEmpty() && single != null) {
            codes.add(single);
        }
        return codes;
    }

    private static String traceIdOf(Span span) {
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
        private final StringBuilder completedReply = new StringBuilder();
        private ChunkType lastTerminalType;
        private String terminalQuestion;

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
            if (chunk.isTerminal() && chunk.getType() != ChunkType.REROUTE
                    && chunk.getType() != ChunkType.THINK) {
                lastTerminalType = chunk.getType();
                // INTERRUPTED / DISAMBIGUATION 的提问只存在于终结 chunk 的 question 字段，
                // 流式 Graph 不写 content，需单独留存供会话上报使用。
                if (chunk.getQuestion() != null && !chunk.getQuestion().isBlank()) {
                    terminalQuestion = chunk.getQuestion();
                }
                // A COMPLETE with content replaces only the current visible segment.
                // A content-less COMPLETE seals the streamed segment as displayed.
                String fullReply = chunk.getType() == ChunkType.COMPLETE && chunk.getContent() != null
                        ? chunk.getContent()
                        : accumulator.length() > 0
                        ? accumulator.toString()
                        : chunk.getReplyContent();
                if (fullReply != null && !fullReply.isEmpty()) {
                    if (completedReply.length() > 0) completedReply.append("\n\n");
                    completedReply.append(fullReply);
                    if (!advisorMode) {
                        sessionStore.addAssistantMessage(sessionId, fullReply);
                    }
                }
                accumulator.setLength(0);
            }
        }

        public String getFullReply() {
            if (accumulator.length() == 0) return completedReply.toString();
            if (completedReply.length() == 0) return accumulator.toString();
            return completedReply + "\n\n" + accumulator;
        }

        public ChunkType getLastTerminalType() {
            return lastTerminalType;
        }

        public String getTerminalQuestion() {
            return terminalQuestion;
        }
    }
}
