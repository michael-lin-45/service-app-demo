package com.mobileagent.app.domain;

import com.mobileagent.app.banking.BalanceAccountSelector;
import com.mobileagent.app.data.RoutingResolution;
import com.mobileagent.app.data.RoutingResult;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.memory.model.ActiveAgentInfo;
import com.mobileagent.app.memory.model.DisambiguationState;
import com.mobileagent.app.memory.model.DomainState;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.memory.model.SuspendedInfo;
import com.mobileagent.app.router.subgraph.ContextRouter;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import com.mobileagent.app.router.subgraph.SubGraphResolver;
import com.mobileagent.app.execution.GraphExecutionEngine;
import com.mobileagent.app.util.TemplateUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.Message;
import reactor.core.publisher.Flux;

import java.util.*;

/**
 * 多子智能体领域服务 - 1-N关系 (1个L1对应N个L2)
 *
 * 适用场景: 理财(WEALTH_FILTER/WEALTH_INTERPRET) 等
 * 特点: 多个子意图之间可切换，需要suspendedAgents、消歧、Phase2意图识别
 */
@Slf4j
public class MultiSubAgentDomainService extends AbstractDomainService {

    private static final String DEFAULT_ROUTING_TEMPLATE = "prompts/l1-context-rules.st";
    private static final String DEFAULT_INTENTION_TEMPLATE = "prompts/l1-intention-rules.st";

    private final SubGraphResolver intentResolver;
    private final String contextRoutingTemplatePath;
    private final String intentRoutingTemplatePath;
    private final String rejectedMessage;
    private final List<IntentInfo> handledIntents;

    private final int maxSuspendedDepth;
    private final long suspendedExpireMinutes;

    // ==================== 构造(Builder) ====================

    private MultiSubAgentDomainService(Builder builder) {
        super(builder.domainName, builder.logTag, builder.domainKey,
                builder.contextRouter, builder.graphExecutionEngine, builder.subGraphRegistry,
                builder.globalSessionStore, builder.activeAgentExpireMinutes,
                builder.l1DomainPairs);
        this.intentResolver = builder.intentResolver;
        this.contextRoutingTemplatePath = builder.contextRoutingTemplatePath != null
                ? builder.contextRoutingTemplatePath : DEFAULT_ROUTING_TEMPLATE;
        this.intentRoutingTemplatePath = builder.intentRoutingTemplatePath != null
                ? builder.intentRoutingTemplatePath : DEFAULT_INTENTION_TEMPLATE;
        this.rejectedMessage = builder.rejectedMessage != null
                ? builder.rejectedMessage : "该功能暂不支持";
        this.handledIntents = builder.handledIntents != null
                ? List.copyOf(builder.handledIntents) : List.of();
        this.maxSuspendedDepth = builder.maxSuspendedDepth;
        this.suspendedExpireMinutes = builder.suspendedExpireMinutes;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private String domainName;
        private String logTag;
        private String domainKey;
        private ContextRouter contextRouter;
        private SubGraphResolver intentResolver;
        private GraphExecutionEngine graphExecutionEngine;
        private SubGraphRegistry subGraphRegistry;
        private MemorySessionStateStoreAdapter globalSessionStore;
        private String contextRoutingTemplatePath;
        private String intentRoutingTemplatePath;
        private String rejectedMessage;
        private List<IntentInfo> handledIntents;
        private int maxSuspendedDepth = 3;
        private long suspendedExpireMinutes = 20;
        private long activeAgentExpireMinutes = 20;
        private int l1DomainPairs = 6;

        public Builder domainName(String domainName) { this.domainName = domainName; return this; }
        public Builder logTag(String logTag) { this.logTag = logTag; return this; }
        public Builder domainKey(String domainKey) { this.domainKey = domainKey; return this; }
        public Builder contextRouter(ContextRouter contextRouter) { this.contextRouter = contextRouter; return this; }
        public Builder intentResolver(SubGraphResolver intentResolver) { this.intentResolver = intentResolver; return this; }
        public Builder graphExecutionEngine(GraphExecutionEngine graphExecutionEngine) { this.graphExecutionEngine = graphExecutionEngine; return this; }
        public Builder subGraphRegistry(SubGraphRegistry subGraphRegistry) { this.subGraphRegistry = subGraphRegistry; return this; }
        public Builder globalSessionStore(MemorySessionStateStoreAdapter globalSessionStore) { this.globalSessionStore = globalSessionStore; return this; }
        public Builder contextRoutingTemplatePath(String contextRoutingTemplatePath) { this.contextRoutingTemplatePath = contextRoutingTemplatePath; return this; }
        public Builder intentRoutingTemplatePath(String intentRoutingTemplatePath) { this.intentRoutingTemplatePath = intentRoutingTemplatePath; return this; }
        public Builder rejectedMessage(String rejectedMessage) { this.rejectedMessage = rejectedMessage; return this; }
        public Builder handledIntents(List<IntentInfo> handledIntents) { this.handledIntents = handledIntents; return this; }
        public Builder maxSuspendedDepth(int maxSuspendedDepth) { this.maxSuspendedDepth = maxSuspendedDepth; return this; }
        public Builder suspendedExpireMinutes(long suspendedExpireMinutes) { this.suspendedExpireMinutes = suspendedExpireMinutes; return this; }
        public Builder activeAgentExpireMinutes(long activeAgentExpireMinutes) { this.activeAgentExpireMinutes = activeAgentExpireMinutes; return this; }
        public Builder l1DomainPairs(int l1DomainPairs) { this.l1DomainPairs = l1DomainPairs; return this; }

        public MultiSubAgentDomainService build() {
            Objects.requireNonNull(domainName, "domainName is required");
            Objects.requireNonNull(logTag, "logTag is required");
            Objects.requireNonNull(domainKey, "domainKey is required");
            Objects.requireNonNull(contextRouter, "contextRouter is required");
            Objects.requireNonNull(intentResolver, "intentResolver is required");
            Objects.requireNonNull(graphExecutionEngine, "graphExecutionEngine is required");
            Objects.requireNonNull(subGraphRegistry, "subGraphRegistry is required");
            Objects.requireNonNull(globalSessionStore, "globalSessionStore is required");
            String routingPath = contextRoutingTemplatePath != null ? contextRoutingTemplatePath : DEFAULT_ROUTING_TEMPLATE;
            String intentionPath = intentRoutingTemplatePath != null ? intentRoutingTemplatePath : DEFAULT_INTENTION_TEMPLATE;
            TemplateUtils.warmUp(routingPath);
            TemplateUtils.warmUp(intentionPath);
            return new MultiSubAgentDomainService(this);
        }
    }

    // ==================== suspendedAgents管理 ====================

    private void suspendOwnAgent(String sessionId, String intent, String threadId) {
        globalSessionStore.updateDomainState(sessionId, getStateKey(), ds -> {
            Map<String, SuspendedInfo> suspended = ds.getSuspendedAgents();

            if (suspended.containsKey(intent)) {
                log.debug("[{}] Suspended agent already exists: session={}, intent={}", logTag, sessionId, intent);
                return;
            }

            if (suspended.size() >= maxSuspendedDepth) {
                suspended.entrySet().stream()
                        .min(Comparator.comparing(e -> e.getValue().getSuspendedAt()))
                        .map(Map.Entry::getKey)
                        .ifPresent(key -> {
                            suspended.remove(key);
                            log.warn("[{}] Exceeded max suspended depth, evicted oldest: {}", logTag, key);
                        });
            }

            long now = System.currentTimeMillis();
            suspended.put(intent, new SuspendedInfo(intent, threadId, now,
                    now + suspendedExpireMinutes * 60 * 1000));
            log.debug("[{}] Suspended agent: session={}, intent={}, threadId={}", logTag, sessionId, intent, threadId);
        });
    }

    private SuspendedInfo getOwnSuspendedAgent(String sessionId, String intent) {
        DomainState ds = globalSessionStore.getDomainState(sessionId, getStateKey());
        if (ds == null || ds.getSuspendedAgents() == null) return null;

        SuspendedInfo info = ds.getSuspendedAgents().get(intent);
        if (info != null && info.isExpired()) {
            globalSessionStore.updateDomainState(sessionId, getStateKey(), d -> {
                if (d.getSuspendedAgents() != null) {
                    d.getSuspendedAgents().remove(intent);
                    if (d.getSuspendedAgents().isEmpty()) {
                        d.setSuspendedAgents(null);
                    }
                }
            });
            return null;
        }
        return info;
    }

    private Map<String, SuspendedInfo> getAllOwnSuspended(String sessionId) {
        DomainState ds = globalSessionStore.getDomainState(sessionId, getStateKey());
        if (ds == null || ds.getSuspendedAgents() == null || ds.getSuspendedAgents().isEmpty()) {
            return Collections.emptyMap();
        }

        // 惰性清理过期项
        ds.getSuspendedAgents().entrySet().removeIf(e -> e.getValue().isExpired());
        if (ds.getSuspendedAgents().isEmpty()) {
            globalSessionStore.updateDomainState(sessionId, getStateKey(), d -> d.setSuspendedAgents(null));
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new HashMap<>(ds.getSuspendedAgents()));
    }

    private void resumeOwnAgent(String sessionId, String intent) {
        globalSessionStore.updateDomainState(sessionId, getStateKey(), ds -> {
            Map<String, SuspendedInfo> suspended = ds.getSuspendedAgents();
            if (suspended != null) {
                suspended.remove(intent);
                if (suspended.isEmpty()) {
                    ds.setSuspendedAgents(null);
                }
            }
        });
    }

    /**
     * Remove a specific intent from suspendedAgents — used when CANCEL cancels an active operation
     * that was also in suspendedAgents (interrupt writes to both activeAgent + suspendedAgents).
     */
    private void removeOwnSuspendedAgent(String sessionId, String intent) {
        globalSessionStore.updateDomainState(sessionId, getStateKey(), ds -> {
            Map<String, SuspendedInfo> suspended = ds.getSuspendedAgents();
            if (suspended != null && suspended.containsKey(intent)) {
                suspended.remove(intent);
                log.info("[{}] Removed suspendedAgent for intent={} (CANCEL cleanup)", logTag, intent);
                if (suspended.isEmpty()) {
                    ds.setSuspendedAgents(null);
                }
            }
        });
    }

    private boolean hasOwnSuspendedAgents(String sessionId) {
        DomainState ds = globalSessionStore.getDomainState(sessionId, getStateKey());
        if (ds == null || ds.getSuspendedAgents() == null || ds.getSuspendedAgents().isEmpty()) {
            return false;
        }

        // 惰性清理过期项
        ds.getSuspendedAgents().entrySet().removeIf(e -> e.getValue().isExpired());
        if (ds.getSuspendedAgents().isEmpty()) {
            globalSessionStore.updateDomainState(sessionId, getStateKey(), d -> d.setSuspendedAgents(null));
            return false;
        }
        return true;
    }

    // ==================== 消歧管理 ====================

    private boolean isInDisambiguation(String sessionId) {
        DomainState ds = globalSessionStore.getDomainState(sessionId, getStateKey());
        return ds != null && ds.getDisambiguation() != null;
    }

    private void setDisambiguationState(String sessionId, DisambiguationState state) {
        globalSessionStore.updateDomainState(sessionId, getStateKey(), ds -> ds.setDisambiguation(state));
    }

    private DisambiguationState getDisambiguationState(String sessionId) {
        DomainState ds = globalSessionStore.getDomainState(sessionId, getStateKey());
        return ds != null ? ds.getDisambiguation() : null;
    }

    private void clearDisambiguationState(String sessionId) {
        globalSessionStore.updateDomainState(sessionId, getStateKey(), ds -> ds.setDisambiguation(null));
    }

    // ==================== 主入口 ====================

    @Override
    public Flux<StreamChunk> handle(String sessionId, String userInput) {
        log.info("[{}] Handling: sessionId={}, input={}", logTag, sessionId, userInput);

        try {
            ActiveAgentInfo activeAgentForRouting = getOwnActiveAgent(sessionId);
            boolean hasActiveAgent = activeAgentForRouting != null;
            String lastQuestion = hasActiveAgent ? activeAgentForRouting.getLastQuestion() : null;
            List<Message> chatHistoryMessages = getChatHistoryAsMessages(sessionId, userInput);

            // 纯账户标签作答：购买图刚问完扣款账户，用户只回一个账户标签（中文「尾号****1234 储蓄卡」、
            // 英文「Wealth account ****5678」）。这类输入没有动作词，L1 偶尔会判成 SWITCH，随后被意图
            // 解析判成 REJECTED，掉进域的「暂不支持」拒绝文案。这里按「活跃购买追问 + 明确账户选择问句 +
            // 标签只匹配本轮候选账户 + 无动作词」做确定性 FOLLOW。
            boolean deterministicAccountAnswer = hasActiveAgent
                    && "WEALTH_PURCHASE".equals(activeAgentForRouting.getIntent())
                    && askedDebitAccountChoice(lastQuestion)
                    && isDebitAccountLabel(userInput)
                    && matchesCandidateAccount(userInput, lastQuestion);
            RoutingResult phase1 = deterministicAccountAnswer
                    ? RoutingResult.builder()
                            .routeType("FOLLOW")
                            .reasoning("扣款账户标签作答直通FOLLOW")
                            .build()
                    : contextRouter.route(sessionId, userInput,
                            buildCurrentAgent(sessionId), hasActiveAgent,
                            contextRoutingTemplatePath, domainName, chatHistoryMessages, lastQuestion);
            log.info("[{}] Phase1: routeType={} (deterministicAccountAnswer={})",
                    logTag, phase1.getRouteType(), deterministicAccountAnswer);

            if (phase1.isFollow() && !isInDisambiguation(sessionId)) {
                ActiveAgentInfo activeAgent = getOwnActiveAgent(sessionId);
                if (activeAgent != null) {
                    return resumeActiveAgent(sessionId, userInput, activeAgent);
                }

                // FOLLOW but no activeAgent (should not happen after hasActiveAgent short-circuit,
                // but kept as defensive check)
                log.info("[{}] FOLLOW but no activeAgent → fallback to SWITCH", logTag);
                phase1 = RoutingResult.builder()
                        .routeType("SWITCH")
                        .reasoning("FOLLOW但无活跃意图,降级为新意图").build();
            }

            // CANCEL: user explicitly cancels current active operation
            // — cancelGraph injects _cancelSignal + resumes L2, L2 detects and routes to cancelExecution
            // — clear activeAgent + suspendedAgent for the cancelled intent
            if (phase1.isCancel()) {
                ActiveAgentInfo activeAgent = getOwnActiveAgent(sessionId);
                if (activeAgent != null) {
                    var graph = subGraphRegistry.getGraph(activeAgent.getIntent());
                    if (graph != null) {
                        String intent = activeAgent.getIntent();
                        String threadId = activeAgent.getThreadId();
                        log.info("[{}] CANCEL: cancelling activeAgent intent={}, threadId={}", logTag, intent, threadId);

                        // Remove from suspendedAgents if present (interrupt writes to both active+suspended)
                        removeOwnSuspendedAgent(sessionId, intent);

                        return graphExecutionEngine.cancelGraph(graph, intent, threadId, userInput)
                                .doOnNext(chunk -> handleActiveAgentState(sessionId, chunk));
                    }
                }
                // No activeAgent → fallback SWITCH (nothing to cancel)
                log.info("[{}] CANCEL but no activeAgent → fallback to SWITCH", logTag);
                phase1 = RoutingResult.builder()
                        .routeType("SWITCH")
                        .reasoning("CANCEL但无活跃线程,降级为新意图").build();
            }

            DisambiguationState disambigState = getDisambiguationState(sessionId);
            String disambigGroupId = disambigState != null ? disambigState.getGroupId() : null;
            String domainIntentScopeList = subGraphRegistry.getDomainIntentScopeDescription(
                    handledIntents.stream().map(IntentInfo::getIntentName).toList(),
                    com.mobileagent.app.i18n.AppLocale.isEnglish(com.mobileagent.app.i18n.TurnContext.locale()));

            boolean disambiguating = isInDisambiguation(sessionId);
            RoutingResolution modelResolution = intentResolver.resolve(sessionId, userInput, phase1, chatHistoryMessages,
                    disambiguating, disambigGroupId, intentRoutingTemplatePath, domainIntentScopeList);
            RoutingResolution resolution = recoverBalanceShortcut(userInput, modelResolution,
                    !hasActiveAgent && !disambiguating && "SWITCH".equals(phase1.getRouteType())
                            && isOwnIntent(BalanceAccountSelector.INTENT)
                            && subGraphRegistry.hasIntent(BalanceAccountSelector.INTENT));

            log.info("[{}] Routing resolution: status={}, intent={}, outOfDomain={}",
                    logTag, resolution.getStatus(), resolution.getIntentName(), resolution.isOutOfDomain());

            if (resolution.isResolved()) {
                String effectiveIntent = resolution.getIntentName();

                if (!isOwnIntent(effectiveIntent)) {
                    log.info("[{}] Cross-domain intent detected: intent={} not in handledIntents, → REROUTE",
                            logTag, effectiveIntent);
                    return Flux.just(StreamChunk.reroute(effectiveIntent, null));
                }

                if (resolution.isOutOfDomain()) {
                    log.info("[{}] Out-of-domain intent detected: intent={}, → REROUTE",
                            logTag, effectiveIntent);
                    return Flux.just(StreamChunk.reroute(effectiveIntent, null));
                }
                // Decide the intent before rejecting an explicit selector in the user's original input.
                if (BalanceAccountSelector.INTENT.equals(effectiveIntent)
                        && BalanceAccountSelector.hasExplicitSelection(userInput)) {
                    String locale = com.mobileagent.app.i18n.TurnContext.locale();
                    return Flux.just(StreamChunk.error(com.mobileagent.app.i18n.Messages.get(
                            BalanceAccountSelector.MESSAGE_KEY, locale)).withOutcome("error", BalanceAccountSelector.REASON));
                }
            }

            if (resolution.isResolved() && activeAgentForRouting != null) {
                String identifiedIntent = resolution.getIntentName();
                if (identifiedIntent != null && identifiedIntent.equals(activeAgentForRouting.getIntent())) {
                    log.info("[{}] Auto-upgrade SWITCH→FOLLOW: identifiedIntent={} matches activeAgent.intent={}",
                            logTag, identifiedIntent, activeAgentForRouting.getIntent());
                    return resumeActiveAgent(sessionId, userInput, activeAgentForRouting);
                }
            }

            return switch (resolution.getStatus()) {
                case RESOLVED -> executeRoute(sessionId, resolution);
                case DISAMBIGUATION -> {
                    ActiveAgentInfo active = getOwnActiveAgent(sessionId);
                    if (active != null) {
                        suspendOwnAgent(sessionId, active.getIntent(), active.getThreadId());
                        clearOwnActiveAgent(sessionId);
                        log.info("[{}] Disambiguation: suspended own activeAgent intent={}, threadId={}", logTag, active.getIntent(), active.getThreadId());
                    }
                    String groupId = resolveGroupId(resolution);
                    if (groupId != null) {
                        setDisambiguationState(sessionId, new DisambiguationState(groupId));
                    }
                    yield Flux.just(StreamChunk.disambiguation(resolution.getQuestion(), resolution.getCandidateIntents()));
                }
                case REJECTED -> Flux.just(StreamChunk.complete(null, rejectedMessage)
                        .withOutcome("fallback", "OUT_OF_SCOPE"));
                case CANCELLED -> {
                    clearDisambiguationState(sessionId);
                    yield Flux.just(StreamChunk.complete(null, "好的,已取消当前操作。还有什么可以帮您的吗？"));
                }
            };

        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            log.error("[{}] Error handling message", logTag, e);
            return Flux.just(StreamChunk.error("处理" + domainName + "请求时出错: " + e.getMessage()));
        }
    }

    // ==================== 路由执行 ====================

    /**
     * 执行路由决议: intent在suspendedAgents中→resume，否则→switch new
     * RESUME由代码根据suspendedAgents状态决定，不由LLM输出。
     */
    private Flux<StreamChunk> executeRoute(String sessionId, RoutingResolution resolution) {
        String intent = resolution.getIntentName();
        if (getOwnSuspendedAgent(sessionId, intent) != null) {
            log.info("[{}] RESUME: intent={} in suspendedAgents", logTag, intent);
            return handleResume(sessionId, intent, resolution.getRewrittenInput());
        }
        return handleSwitchNew(sessionId, intent, resolution.getRewrittenInput());
    }

    private Flux<StreamChunk> handleSwitchNew(String sessionId, String intent, String rewrittenInput) {
        ActiveAgentInfo currentActive = getOwnActiveAgent(sessionId);
        if (currentActive != null) {
            suspendOwnAgent(sessionId, currentActive.getIntent(), currentActive.getThreadId());
            log.info("[{}] Suspended current: intent={}, threadId={}", logTag, currentActive.getIntent(), currentActive.getThreadId());
        }
        return executeNewAgent(sessionId, intent, rewrittenInput);
    }

    private Flux<StreamChunk> handleResume(String sessionId, String intent, String userInput) {
        SuspendedInfo suspendedInfo = getOwnSuspendedAgent(sessionId, intent);
        if (suspendedInfo == null) {
            log.warn("[{}] RESUME but no suspended agent for intent={}, fallback to SWITCH", logTag, intent);
            return handleSwitchNew(sessionId, intent, userInput);
        }

        ActiveAgentInfo currentActive = getOwnActiveAgent(sessionId);
        if (currentActive != null && !currentActive.getIntent().equals(suspendedInfo.getIntent())) {
            suspendOwnAgent(sessionId, currentActive.getIntent(), currentActive.getThreadId());
        }

        resumeOwnAgent(sessionId, intent);

        String threadId = suspendedInfo.getThreadId();
        log.info("[{}] RESUME with checkpoint: intent={}, threadId={}", logTag, intent, threadId);

        var graph = subGraphRegistry.getGraph(intent);
        if (graph == null) {
            return Flux.just(StreamChunk.error("Graph not found for intent: " + intent));
        }

        setOwnActiveAgent(sessionId, intent, threadId);

        return graphExecutionEngine.resumeGraph(graph, intent, userInput, threadId)
                .doOnNext(chunk -> handleActiveAgentState(sessionId, chunk));
    }

    // ==================== L1 Context Adoption Overrides ====================

    /**
     * 报告本域的挂起子图上下文 — Multi域有 suspendedAgents，需要报告
     */
    @Override
    protected List<L1ContextSnapshot.SuspendedContext> collectSuspendedContexts(String sessionId) {
        Map<String, SuspendedInfo> suspended = getAllOwnSuspended(sessionId);
        if (suspended.isEmpty()) return List.of();
        return suspended.values().stream()
            .map(info -> new L1ContextSnapshot.SuspendedContext(
                domainKey, info.getIntent(), info.getThreadId()))
            .toList();
    }

    /**
     * 释放挂起子图所有权（仅当意图在 inheritedIntents 中）— 不 abort checkpoint
     *
     * <p>从 suspendedAgents map 中移除匹配的条目。
     * L2 checkpoint 由 L2GraphTool 通过 _cancelSignal 让 L2 子图走 cancelExecution 干净终止，
     * 或正常执行完毕后 GES 自动清理。
     */
    @Override
    protected void releaseSuspendedIfInherited(String sessionId, List<String> inheritedIntents) {
        Map<String, SuspendedInfo> suspended = getAllOwnSuspended(sessionId);
        if (suspended.isEmpty()) return;

        List<String> toRelease = suspended.values().stream()
            .map(SuspendedInfo::getIntent)
            .filter(inheritedIntents::contains)
            .toList();

        for (String intent : toRelease) {
            SuspendedInfo info = suspended.get(intent);
            if (info != null) {
                log.info("[{}] Releasing inherited suspendedAgent (checkpoint preserved for L2GraphTool): intent={}, threadId={}",
                    logTag, info.getIntent(), info.getThreadId());
            }
        }

        if (!toRelease.isEmpty()) {
            globalSessionStore.updateDomainState(sessionId, getStateKey(), ds -> {
                Map<String, SuspendedInfo> sus = ds.getSuspendedAgents();
                if (sus != null) {
                    toRelease.forEach(sus::remove);
                    if (sus.isEmpty()) {
                        ds.setSuspendedAgents(null);
                    }
                }
            });
        }
    }

    // ==================== 工具方法 ====================

    private String resolveGroupId(RoutingResolution resolution) {
        if (resolution.getCandidateIntents() != null && !resolution.getCandidateIntents().isEmpty()) {
            for (String candidate : resolution.getCandidateIntents()) {
                SubGraphRegistry.IntentGroup group = subGraphRegistry.findGroupByIntent(candidate);
                if (group != null) {
                    return group.getGroupId();
                }
            }
        }
        return null;
    }

    // ==================== 状态管理 ====================

    @Override
    public void clearSession(String sessionId) {
        globalSessionStore.updateDomainState(sessionId, getStateKey(), ds -> {
            ds.setActiveAgent(null);
            ds.setSuspendedAgents(null);
            ds.setDisambiguation(null);
        });
    }

    @Override
    public String getSessionStateDescription(String sessionId) {
        StringBuilder sb = new StringBuilder();
        ActiveAgentInfo active = getOwnActiveAgent(sessionId);
        Map<String, SuspendedInfo> suspended = getAllOwnSuspended(sessionId);
        DisambiguationState disambiguation = getDisambiguationState(sessionId);

        if (disambiguation != null) {
            sb.append("当前在消歧模式: 意图组=").append(disambiguation.getGroupId());
        } else if (active != null) {
            sb.append("当前活跃意图: ").append(active.getIntent());
        } else {
            sb.append("当前无活跃意图");
        }

        if (!suspended.isEmpty()) {
            sb.append("\n挂起的意图: ");
            for (SuspendedInfo info : suspended.values()) {
                sb.append(info.getIntent()).append(" ");
            }
        }

        return sb.toString();
    }

    @Override
    public List<IntentInfo> getHandledIntents() {
        return handledIntents;
    }

    // Only the two read-only quick replies emitted by ChatView. Never infer from a
    // rewrite, an account identifier, a compound request or a pending answer.
    static RoutingResolution recoverBalanceShortcut(String input, RoutingResolution result, boolean newBalanceTurn) {
        if (!newBalanceTurn || !("查一下我的账户余额".equals(input) || "What's my balance?".equals(input))) {
            return result;
        }
        String intent = result.getIntentName();
        if (result.getStatus() == RoutingResolution.RoutingStatus.REJECTED
                || (result.isOutOfDomain() && (intent == null || "UNKNOWN".equalsIgnoreCase(intent)
                        || BalanceAccountSelector.INTENT.equals(intent)))) {
            log.info("[BillService] Recovered read-only balance shortcut after status={}, intent={}",
                    result.getStatus(), intent);
            return RoutingResolution.resolved(BalanceAccountSelector.INTENT, input, "SWITCH");
        }
        return result;
    }

    private boolean isOwnIntent(String intentName) {
        if (intentName == null || "UNKNOWN".equalsIgnoreCase(intentName)) return false;
        return handledIntents.stream()
                .anyMatch(info -> info.getIntentName().equals(intentName));
    }

    /** 上一问是否就是“请选择扣款账户”这个明确的账户选择问句（不是任何含“扣款账户”的句子）。 */
    private static boolean askedDebitAccountChoice(String lastQuestion) {
        if (lastQuestion == null) return false;
        String lower = lastQuestion.toLowerCase();
        return lastQuestion.contains("请选择扣款账户") || lower.contains("select a debit account");
    }

    /** 输入是否形如账户标签（含尾号/掩码账号/ending 1234），且不是带动作的整句。 */
    private static boolean isDebitAccountLabel(String userInput) {
        if (userInput == null) return false;
        String text = userInput.trim();
        if (text.isEmpty() || text.length() > 64) return false;
        if (!DEBIT_ACCOUNT_LABEL.matcher(text).matches()) return false;
        // 带动作（改买/换购/购买/赎回/取消/确认/切换…）的整句不得被吞成账户作答，交回 L1 处理。
        return !ACTION_WORD.matcher(text).find();
    }

    /** 账户标签必须匹配本轮实际候选账户：用户输入里的数字片段要出现在上一问的候选列表里。 */
    private static boolean matchesCandidateAccount(String userInput, String lastQuestion) {
        if (userInput == null || lastQuestion == null) return false;
        var matcher = DIGIT_RUN.matcher(userInput);
        while (matcher.find()) {
            if (lastQuestion.contains(matcher.group())) return true;
        }
        return false;
    }

    private static final java.util.regex.Pattern DEBIT_ACCOUNT_LABEL = java.util.regex.Pattern.compile(
            "(?s).*(?:尾号|\\*{2,}\\d{2,}|ending\\s+(?:in\\s+)?\\d{3,4}).*",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    private static final java.util.regex.Pattern ACTION_WORD = java.util.regex.Pattern.compile(
            "改买|换购|换成|更换|购买|买入|赎回|取消|确认|切换|转入|转出|buy|purchase|switch|change|cancel|confirm|redeem|replace",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    private static final java.util.regex.Pattern DIGIT_RUN = java.util.regex.Pattern.compile("\\d{3,}");
}
