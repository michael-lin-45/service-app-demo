package com.mobileagent.app.observability;

import io.micrometer.core.instrument.Counter;
import com.mobileagent.app.observability.MetricsRegistry;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * AI 可观测指标注册中心 — 15 项 MVP 指标 Micrometer Meter
 *
 * 指标命名遵循 OTel SemConv 风格: agent.{domain}.{metric} / llm.{metric}
 *
 * 指标清单 (15项 MVP):
 *   ── llm.* (5项, ObsChatModel 自动采集) ──
 *   [C] llm.token.input             — LLM 输入 token 数
 *   [C] llm.token.output            — LLM 输出 token 数
 *   [H] llm.first_token.latency     — 首 token 延迟
 *   [H] llm.operation.duration      — LLM 总操作耗时
 *   [C] llm.error.count             — LLM 错误计数
 *
 *   ── agent.* (10项, 业务埋点) ──
 *   [C] agent.router.decision.outcome — 路由决策结果 (layer/decision/domain tag)
 *   [C] agent.intent.accuracy        — 意图准确率四态标签
 *   [H] agent.rewrite.accuracy       — 改写准确率
 *   [T] agent.workflow.execution.duration — 子图执行耗时 (intent/graph tag)
 *   [C] agent.workflow.interrupt     — 子图中断次数 (intent/interrupt_node tag)
 *   [H] agent.slot.askback.total     — 追问槽位总数
 *   [C] agent.tool.call.count        — 工具调用计数 (tool_name/result tag)
 *   [T] agent.tool.call.duration     — 工具调用耗时 (tool_name tag)
 *   [C] agent.skill.outcome          — 技能执行结果 (skill_name/result tag)
 *   [C] agent.session.completed      — 会话正常完成 (intent/result tag)
 *   [C] agent.business.outcome       — 业务结果 (intent/result tag)
 *
 * Tag 基数预算规则 (§2.4):
 *   禁止 user.id / session.id / trace.id / 原始 prompt / 原始金额 进入 Metric Tag。
 */
@Slf4j
@Component
public class ObservabilityMetrics {

    private final MeterRegistry meterRegistry;

    /** 集中式指标注册表（T-K P6）：新指标走 deepflux.* 前缀；存量 22 个调用保持不变 */
    private final MetricsRegistry metricsRegistry;

    // ── Atomic 状态（供 Gauge 使用）──
    private final AtomicLong suspendDepth = new AtomicLong(0);
    private final AtomicLong activeSessionCount = new AtomicLong(0);

    // ── 动态 Counter/Timer 缓存（支持任意 tag 组合）──
    private final Map<String, Counter> counterCache = new ConcurrentHashMap<>();
    private final Map<String, Timer> timerCache = new ConcurrentHashMap<>();
    private final Map<String, DistributionSummary> summaryCache = new ConcurrentHashMap<>();

    // ── Meter 声明 ──
    private Counter intentRecognized;
    private DistributionSummary intentConfidence;
    private Counter routerDecisionHit;
    private Counter routerDecisionLlm;
    private Counter routerDecisionFail;
    private Counter stateTransitionFollow;
    private Counter stateTransitionSwitch;
    private Counter stateTransitionResume;
    private DistributionSummary slotAskbackTotal;
    private Timer workflowExecutionDuration;
    private Counter workflowInterrupt;
    private Counter sessionCompleted;
    private Counter sessionAbandoned;
    private Counter businessOutcomeSuccess;
    private Counter businessOutcomeFail;
    private DistributionSummary extractionCompleteness;
    private Counter rewriteTotal;
    private DistributionSummary rewriteAccuracy;
    private Counter rewritePass;
    private Timer toolCallDuration;

    // ==================== 指标 description 真值表（0914 噪音治理） ====================

    /**
     * 同名 instrument 的 description 必须**逐字一致**，否则 otelcol 的 prometheusexporter
     * 每一轮采集都会打印一条
     * {@code Instrument description conflict, using existing}（INFO）。
     *
     * <p>成因：同一个 instrument 名会被**多处以不同 tag 组合**注册
     * （静态声明 + {@link #recordCounter}/{@link #recordTimer} 动态路径），
     * 而 exporter 按「instrument 名」粒度只保存一个 description —— 谁先到谁定稿。
     * 本表是这些名字的**唯一描述来源**：静态声明与动态注册都必须经
     * {@link #descriptionFor(String)} 取描述，禁止各处各写一份。</p>
     */
    private static final Map<String, String> DESCRIPTIONS = Map.ofEntries(
            Map.entry("agent.intent.recognized", "L0 intent recognition count"),
            Map.entry("agent.intent.confidence", "L0 intent confidence score distribution"),
            Map.entry("agent.router.decision.outcome",
                    "Router decisions by outcome, tagged layer/decision/domain"),
            Map.entry("agent.state.transition",
                    "State machine transitions, tagged FOLLOW/SWITCH/RESUME"),
            Map.entry("agent.slot.askback.total", "Number of askback slots per interaction"),
            Map.entry("agent.workflow.execution.duration", "SubGraph execution duration"),
            Map.entry("agent.workflow.interrupt", "SubGraph interruptBefore count"),
            Map.entry("agent.state.suspend.depth", "Current suspended agent queue depth"),
            Map.entry("agent.session.completed", "Sessions completed normally"),
            Map.entry("agent.session.abandoned", "Sessions abandoned abnormally"),
            Map.entry("agent.session.active", "Current active session count"),
            Map.entry("agent.business.outcome", "Business operation outcomes"),
            Map.entry("agent.extraction.completeness", "Parameter extraction completeness rate"),
            Map.entry("agent.rewrite.total", "Total rewrite attempts"),
            Map.entry("agent.rewrite.accuracy", "Rewrite accuracy rate"),
            Map.entry("agent.rewrite.pass", "Rewrite attempts that passed the rule check"),
            Map.entry("agent.tool.call.duration", "Tool call duration"),
            Map.entry("agent.tool.call.count", "Tool call count"),
            Map.entry("agent.intent.accuracy", "Intent accuracy by state"),
            Map.entry("agent.l1.call", "L1 rewrite call count"),
            Map.entry("agent.reroute.count", "Domain reroute count"),
            Map.entry("agent.skill.outcome", "Skill execution outcomes"));

    /** 未登记名字的兜底描述（保证动态注册永不产出空 description）。 */
    private static final String DYNAMIC_DESCRIPTION = "Internal dynamic observability meter";

    private static String descriptionFor(String name) {
        return DESCRIPTIONS.getOrDefault(name, DYNAMIC_DESCRIPTION);
    }

    public ObservabilityMetrics(MeterRegistry meterRegistry, MetricsRegistry metricsRegistry) {
        this.meterRegistry = meterRegistry;
        this.metricsRegistry = metricsRegistry;
    }

    @PostConstruct
    public void init() {
        log.info("[ObservabilityMetrics] Registering AI observability meters...");

        // ── Batch 1: L0 意图识别 ──
        intentRecognized = Counter.builder("agent.intent.recognized")
                .description(descriptionFor("agent.intent.recognized"))
                .register(meterRegistry);

        intentConfidence = DistributionSummary.builder("agent.intent.confidence")
                .description(descriptionFor("agent.intent.confidence"))
                .publishPercentiles(0.5, 0.75, 0.9, 0.95, 0.99)
                .register(meterRegistry);

        // ── Batch 1: 路由决策结果 ──
        // 0914 噪音治理：以下三个 Counter 共用同一 instrument 名，
        // description 必须完全一致（靠 outcome tag 区分），否则 exporter 每轮刷 description conflict。
        routerDecisionHit = Counter.builder("agent.router.decision.outcome")
                .description(descriptionFor("agent.router.decision.outcome"))
                .tag("outcome", "hit")
                .register(meterRegistry);

        routerDecisionLlm = Counter.builder("agent.router.decision.outcome")
                .description(descriptionFor("agent.router.decision.outcome"))
                .tag("outcome", "llm_fallback")
                .register(meterRegistry);

        routerDecisionFail = Counter.builder("agent.router.decision.outcome")
                .description(descriptionFor("agent.router.decision.outcome"))
                .tag("outcome", "fail")
                .register(meterRegistry);

        // ── Batch 2: 状态机转换 ──
        // 同上：三种转换共用一个 instrument 名，description 必须一致。
        stateTransitionFollow = Counter.builder("agent.state.transition")
                .description(descriptionFor("agent.state.transition"))
                .tag("transition", "FOLLOW")
                .register(meterRegistry);

        stateTransitionSwitch = Counter.builder("agent.state.transition")
                .description(descriptionFor("agent.state.transition"))
                .tag("transition", "SWITCH")
                .register(meterRegistry);

        stateTransitionResume = Counter.builder("agent.state.transition")
                .description(descriptionFor("agent.state.transition"))
                .tag("transition", "RESUME")
                .register(meterRegistry);

        // ── Batch 3: 追问槽位 ──
        slotAskbackTotal = DistributionSummary.builder("agent.slot.askback.total")
                .description(descriptionFor("agent.slot.askback.total"))
                .register(meterRegistry);

        // ── Batch 4: 子图执行 ──
        workflowExecutionDuration = Timer.builder("agent.workflow.execution.duration")
                .description(descriptionFor("agent.workflow.execution.duration"))
                .publishPercentiles(0.5, 0.75, 0.9, 0.95, 0.99)
                .register(meterRegistry);

        workflowInterrupt = Counter.builder("agent.workflow.interrupt")
                .description(descriptionFor("agent.workflow.interrupt"))
                .register(meterRegistry);

        // ── Gauge: 挂起 Agent 深度 ──
        Gauge.builder("agent.state.suspend.depth", suspendDepth, AtomicLong::get)
                .description(descriptionFor("agent.state.suspend.depth"))
                .register(meterRegistry);

        // ── Batch 3: Session 生命周期 ──
        sessionCompleted = Counter.builder("agent.session.completed")
                .description(descriptionFor("agent.session.completed"))
                .register(meterRegistry);

        sessionAbandoned = Counter.builder("agent.session.abandoned")
                .description(descriptionFor("agent.session.abandoned"))
                .register(meterRegistry);

        // ── Gauge: 活跃会话数 ──
        Gauge.builder("agent.session.active", activeSessionCount, AtomicLong::get)
                .description(descriptionFor("agent.session.active"))
                .register(meterRegistry);

        // ── Batch 4: 业务结果 ──
        businessOutcomeSuccess = Counter.builder("agent.business.outcome")
                .description(descriptionFor("agent.business.outcome"))
                .tag("outcome", "success")
                .register(meterRegistry);

        businessOutcomeFail = Counter.builder("agent.business.outcome")
                .description(descriptionFor("agent.business.outcome"))
                .tag("outcome", "fail")
                .register(meterRegistry);

        // ── Batch 4: 参数提取 ──
        extractionCompleteness = DistributionSummary.builder("agent.extraction.completeness")
                .description(descriptionFor("agent.extraction.completeness"))
                .publishPercentiles(0.5, 0.9, 0.95)
                .register(meterRegistry);

        // ── L1 改写准确率 ──
        rewriteTotal = Counter.builder("agent.rewrite.total")
                .description(descriptionFor("agent.rewrite.total"))
                .register(meterRegistry);

        rewriteAccuracy = DistributionSummary.builder("agent.rewrite.accuracy")
                .description(descriptionFor("agent.rewrite.accuracy"))
                .register(meterRegistry);

        rewritePass = Counter.builder("agent.rewrite.pass")
                .description(descriptionFor("agent.rewrite.pass"))
                .register(meterRegistry);

        // ── LLM 调用计时 ──
        // 0914 噪音治理：此处**故意不再注册** gen_ai.client.operation.duration。
        // 该 instrument 由受治理目录（RUN-005）在 MetricsRegistry/MicrometerMetricRecorder 中
        // 以 **Histogram + catalog 桶** 注册，而原遗留声明用 publishPercentiles 产出 **Summary**，
        // 两者同名不同型 ⇒ prometheusexporter 只保留先到的 SUMMARY 并丢弃 HISTOGRAM
        // （日志：failed to convert metric gen_ai.client.operation.duration:
        //   existing: SUMMARY, dropped: HISTOGRAM）⇒ 直方图桶全部丢失。
        // 该遗留字段原本无任何调用方（startLlmTimer/stopLlmTimer 为零引用），故整体移除，
        // 让受治理目录成为该指标的唯一 owner。

        // ── 工具调用耗时 ──
        toolCallDuration = Timer.builder("agent.tool.call.duration")
                .description(descriptionFor("agent.tool.call.duration"))
                .tag("tool_name", "default")
                .publishPercentiles(0.5, 0.75, 0.9, 0.95, 0.99)
                .register(meterRegistry);

        log.info("[ObservabilityMetrics] All meters registered: {} meters",
                meterRegistry.getMeters().size());
    }

    // ==================== 统一动态 Counter/Timer 方法 ====================

    /**
     * 记录带动态 tag 的 Counter。
     * 使用缓存避免重复创建相同 tag 组合的 Counter。
     *
     * @param name 指标名称 (如 "agent.router.decision.outcome")
     * @param tags 动态 tag (key1, value1, key2, value2, ...)
     */
    public void recordCounter(String name, String... tags) {
        safeRecord(() -> {
            String cacheKey = buildCacheKey(name, tags);
            Counter counter = counterCache.computeIfAbsent(cacheKey, k ->
                    Counter.builder(name)
                            .description(descriptionFor(name))
                            .tags(tags)
                            .register(meterRegistry));
            counter.increment();
        });
    }

    /**
     * 记录带动态 tag 的 Timer。
     *
     * @param name       指标名称
     * @param durationMs 耗时(毫秒)
     * @param tags       动态 tag (key1, value1, key2, value2, ...)
     */
    public void recordTimer(String name, long durationMs, String... tags) {
        safeRecord(() -> timerFor(name, tags).record(durationMs, TimeUnit.MILLISECONDS));
    }

    /**
     * 记录带动态 tag 的 DistributionSummary。
     *
     * @param name  指标名称
     * @param value 记录值
     * @param tags  动态 tag (key1, value1, key2, value2, ...)
     */
    public void recordSummary(String name, double value, String... tags) {
        safeRecord(() -> {
            String cacheKey = buildCacheKey(name, tags);
            DistributionSummary summary = summaryCache.computeIfAbsent(cacheKey, k ->
                    DistributionSummary.builder(name)
                            .description(descriptionFor(name))
                            .tags(tags)
                            .publishPercentiles(0.5, 0.75, 0.9, 0.95, 0.99)
                            .register(meterRegistry));
            summary.record(value);
        });
    }

    /**
     * Stable-ID path for new bank-defined counters. Existing name-based methods remain during
     * dual-write/parity migration and must not be used for new catalog metrics.
     */
    public void recordCatalogCounter(String metricId, double amount, String... tags) {
        metricsRegistry.recordCatalogCounter(metricId, amount, tags);
    }

    /** Stable-ID path for governed duration histograms. */
    public void recordCatalogDuration(String metricId, long durationMs, String... tags) {
        metricsRegistry.recordCatalogDuration(metricId, durationMs, tags);
    }

    /** Stable-ID path for governed score/distribution values. */
    public void recordCatalogValue(String metricId, double value, String... tags) {
        metricsRegistry.recordCatalogValue(metricId, value, tags);
    }

    /** Stable-ID path for governed gauges. */
    public void setCatalogGauge(String metricId, double value, String... tags) {
        metricsRegistry.setCatalogGauge(metricId, value, tags);
    }

    /**
     * 启动一个带 tag 的 Timer.Sample（用于测量耗时）。
     */
    public Timer.Sample startTimer() {
        return Timer.start(meterRegistry);
    }

    /**
     * 停止 Timer.Sample 并记录到带 tag 的 Timer。
     */
    public void stopTimer(Timer.Sample sample, String name, String... tags) {
        safeRecord(() -> sample.stop(timerFor(name, tags)));
    }

    /**
     * 取得（必要时创建）带 tag 的 Timer。
     *
     * <p>所有耗时型动态注册的**唯一入口**：description 统一取自
     * {@link #descriptionFor(String)}，百分位配置也只有这里一份，
     * 保证同名 instrument 在任何注册路径下配置完全一致
     * （否则 otelcol 会刷 description conflict）。</p>
     */
    private Timer timerFor(String name, String... tags) {
        return timerCache.computeIfAbsent(buildCacheKey(name, tags), k ->
                Timer.builder(name)
                        .description(descriptionFor(name))
                        .tags(tags)
                        .publishPercentiles(0.5, 0.75, 0.9, 0.95, 0.99)
                        .register(meterRegistry));
    }

    /** 构建缓存 key：name + tags 拼接 */
    private String buildCacheKey(String name, String... tags) {
        StringBuilder sb = new StringBuilder(name);
        if (tags != null) {
            for (String tag : tags) {
                sb.append('|').append(tag);
            }
        }
        return sb.toString();
    }

    // ==================== 便捷记录方法（现有） ====================

    /** L0 意图识别成功 */
    public void recordIntentRecognized(String intent, double confidence) {
        safeRecord(() -> {
            intentRecognized.increment();
            intentConfidence.record(confidence);
        });
    }

    /** 路由决策：确定性命中 */
    public void recordRouterHit() {
        safeRecord(() -> routerDecisionHit.increment());
    }

    /** 路由决策：LLM 兜底 */
    public void recordRouterLlmFallback() {
        safeRecord(() -> routerDecisionLlm.increment());
    }

    /** 路由决策：失败回退 CHAT */
    public void recordRouterFail() {
        safeRecord(() -> routerDecisionFail.increment());
    }

    /**
     * 路由决策：带 layer/decision/domain tag 的完整记录。
     * 用于 OTel 观测后端按维度聚合。
     *
     * @param layer    路由层级 (L0/L1)
     * @param decision 决策类型 (hit/llm_fallback/fail)
     * @param domain   路由到的领域 (TRANSFER/BILL/WEALTH/CHAT/UNSUPPORTED)
     */
    public void recordRouterDecision(String layer, String decision, String domain) {
        recordCounter("agent.router.decision.outcome",
                "layer", layer, "decision", decision, "domain", domain);
    }

    /** 状态机转换 FOLLOW */
    public void recordStateTransitionFollow() {
        safeRecord(() -> stateTransitionFollow.increment());
    }

    /** 状态机转换 SWITCH */
    public void recordStateTransitionSwitch() {
        safeRecord(() -> stateTransitionSwitch.increment());
    }

    /** 状态机转换 RESUME */
    public void recordStateTransitionResume() {
        safeRecord(() -> stateTransitionResume.increment());
    }

    /** 通用状态转换记录 */
    public void recordStateTransition(String transition) {
        safeRecord(() -> {
            switch (transition.toUpperCase()) {
                case "FOLLOW":
                    stateTransitionFollow.increment();
                    break;
                case "SWITCH":
                    stateTransitionSwitch.increment();
                    break;
                case "RESUME":
                    stateTransitionResume.increment();
                    break;
                default:
                    break;
            }
        });
    }

    /** 追问槽位数 */
    public void recordSlotAskbackTotal(int count) {
        safeRecord(() -> slotAskbackTotal.record(count));
    }

    /**
     * 追问槽位埋点 — 每次追问时递增，可在会话结束时汇总。
     */
    public void incrementAskbackSlot() {
        safeRecord(() -> slotAskbackTotal.record(1));
    }

    /** 子图执行计时 */
    public Timer.Sample startWorkflowTimer() {
        return Timer.start(meterRegistry);
    }

    /** 子图执行计时结束 */
    public void stopWorkflowTimer(Timer.Sample sample) {
        safeRecord(() -> sample.stop(workflowExecutionDuration));
    }

    /**
     * 子图执行计时 — 带 intent/graph tag。
     */
    public void recordWorkflowDuration(String intent, String graphName, long durationMs) {
        recordTimer("agent.workflow.execution.duration", durationMs,
                "intent", intent, "graph", graphName);
    }

    /** 子图中断 */
    public void recordWorkflowInterrupt() {
        safeRecord(() -> workflowInterrupt.increment());
    }

    /**
     * 子图中断 — 带 intent/interrupt_node tag。
     */
    public void recordWorkflowInterrupt(String intent, String interruptNode) {
        recordCounter("agent.workflow.interrupt",
                "intent", intent, "interrupt_node", interruptNode);
    }

    /** 设置挂起深度 */
    public void setSuspendDepth(long depth) {
        suspendDepth.set(depth);
    }

    /** 会话正常完成 */
    public void recordSessionCompleted() {
        safeRecord(() -> {
            sessionCompleted.increment();
            activeSessionCount.decrementAndGet();
        });
    }

    /**
     * 会话完成 — 带 intent/result tag。
     */
    public void recordSessionCompleted(String intent, String result) {
        recordCounter("agent.session.completed",
                "intent", intent, "result", result);
    }

    /** Close a tracked session without treating the turn as abandoned. */
    public void recordSessionClosed() {
        safeRecord(() -> activeSessionCount.updateAndGet(v -> Math.max(0, v - 1)));
    }

    /** 会话异常放弃 */
    public void recordSessionAbandoned() {
        safeRecord(() -> {
            sessionAbandoned.increment();
            activeSessionCount.decrementAndGet();
        });
    }

    /** 会话创建 */
    public void recordSessionCreated() {
        activeSessionCount.incrementAndGet();
    }

    /** 业务操作成功 */
    public void recordBusinessSuccess() {
        safeRecord(() -> businessOutcomeSuccess.increment());
    }

    /** 业务操作失败 */
    public void recordBusinessFail() {
        safeRecord(() -> businessOutcomeFail.increment());
    }

    /**
     * 业务结果 — 带 intent/result tag。
     */
    public void recordBusinessOutcome(String intent, String result) {
        recordCounter("agent.business.outcome",
                "intent", intent, "result", result);
    }

    /** 参数提取完整率 */
    public void recordExtractionCompleteness(double rate) {
        safeRecord(() -> extractionCompleteness.record(rate));
    }

    /** 改写总数 */
    public void recordRewriteTotal() {
        safeRecord(() -> rewriteTotal.increment());
    }

    /** 改写准确率 */
    public void recordRewriteAccuracy(double rate) {
        safeRecord(() -> rewriteAccuracy.record(rate));
    }

    /**
     * 改写准确率 — 带规则检查 tag (轻量信号)。
     * rule_check: pass / entity_lost / amount_not_normalized / pronoun_unresolved
     */
    public void recordRewriteAccuracy(String ruleCheck, String domain) {
        recordSummary("agent.rewrite.accuracy", "pass".equals(ruleCheck) ? 1.0 : 0.0,
                "rule_check", ruleCheck, "domain", domain);
        if ("pass".equals(ruleCheck)) {
            safeRecord(() -> rewritePass.increment());
        }
    }

    // 0914 噪音治理：原 startLlmTimer()/stopLlmTimer() 与 llmCallDuration 字段一并移除。
    // 它们是零引用的死代码，但会在启动时以 SUMMARY 抢先注册 gen_ai.client.operation.duration，
    // 把受治理目录（RUN-005）的 HISTOGRAM 挤掉。LLM 耗时统一走
    // metricsRegistry.recordCatalogDuration("RUN-005", ms, tags)（见 ObsChatModel）。

    // ==================== 新增指标方法 ====================

    /**
     * 待审批任务计数（UpDownCounter，T-J P7 §4.5）。
     * 人工中断 +1，审批完成 -1；经集中式 MetricsRegistry 暴露为 deepflux.workflow.pending_approval。
     *
     * @param delta 变化量（+1 中断 / -1 审批完成）
     * @param intent 触发意图（tag）
     */
    public void recordPendingApproval(long delta, String intent) {
        metricsRegistry.addUpDown("workflow.pending_approval", delta,
                "intent", (intent != null && !intent.isBlank()) ? intent : "UNKNOWN");
    }

    /**
     * 意图准确率 — 四态标签 (§5.7)。
     * state: correct / fuzzy / error / disambiguated
     */
    public void recordIntentAccuracy(String state, String intentPredicted, String intentActual) {
        recordCounter("agent.intent.accuracy",
                "state", state, "intent_predicted", intentPredicted,
                "intent_actual", intentActual);
    }

    /**
     * L1 层调用计数（FOLLOW/SWITCH/RESUME 上下文路由 + intent_identify 意图识别）。
     * 用于解锁 P0-5/P1-2：后端 OtlpParserService 对 metric 名含 "l1.call" 累加 agent_call:L1。
     */
    public void recordL1Call(String type, String domain) {
        recordCounter("agent.l1.call", "type", type, "domain", domain);
    }

    /**
     * REROUTE 计数（L1→L0 重新路由）。
     * 用于解锁 C3：后端从 H2 agent.reroute.count 聚合 rerouteRate。
     */
    public void recordReroute(String domain) {
        recordCounter("agent.reroute.count", "domain", domain);
    }

    /**
     * 技能执行结果。
     */
    public void recordSkillOutcome(String skillName, String result) {
        recordCounter("agent.skill.outcome",
                "skill_name", skillName, "result", result);
    }

    /**
     * 工具调用计数。
     */
    public void recordToolCallCount(String toolName, String result) {
        recordCounter("agent.tool.call.count",
                "tool_name", toolName, "result", result);
    }

    /**
     * 工具调用耗时。
     */
    public void recordToolCallDuration(String toolName, long durationMs) {
        recordTimer("agent.tool.call.duration", durationMs,
                "tool_name", toolName);
    }

    /**
     * 工具调用 — 启动计时。
     */
    public Timer.Sample startToolTimer() {
        return Timer.start(meterRegistry);
    }

    /**
     * 工具调用 — 记录计数+停止计时。
     */
    public void stopToolTimer(Timer.Sample sample, String toolName, String result) {
        safeRecord(() -> {
            recordToolCallCount(toolName, result);
            sample.stop(timerFor("agent.tool.call.duration", "tool_name", toolName));
        });
    }

    /**
     * 工具调用计数（带扩展 tag，如 category=mcp）。
     * 用于 MCP / 第三方工具调用统一埋点，extraTags 合并进 Counter tag。
     *
     * @param toolName   工具名（MCP 场景为 "MCP:<tool>"）
     * @param result     调用结果 (start/success/fail)
     * @param extraTags  扩展 tag（如 category=mcp），可为空
     */
    public void recordToolCallCount(String toolName, String result, Map<String, String> extraTags) {
        recordCounter("agent.tool.call.count", appendExtraTags(new String[]{"tool_name", toolName, "result", result}, extraTags));
    }

    /**
     * 工具调用耗时（带扩展 tag，如 category=mcp）。
     *
     * @param toolName   工具名（MCP 场景为 "MCP:<tool>"）
     * @param durationMs 耗时(毫秒)
     * @param extraTags  扩展 tag（如 category=mcp），可为空
     */
    public void recordToolCallDuration(String toolName, long durationMs, Map<String, String> extraTags) {
        recordTimer("agent.tool.call.duration", durationMs, appendExtraTags(new String[]{"tool_name", toolName}, extraTags));
    }

    /** 将扩展 tag Map 追加到基础 tag 数组（奇数 key/value 交替） */
    private String[] appendExtraTags(String[] base, Map<String, String> extraTags) {
        if (extraTags == null || extraTags.isEmpty()) return base;
        String[] out = new String[base.length + extraTags.size() * 2];
        System.arraycopy(base, 0, out, 0, base.length);
        int i = base.length;
        for (Map.Entry<String, String> e : extraTags.entrySet()) {
            out[i++] = e.getKey();
            out[i++] = e.getValue();
        }
        return out;
    }

    // ==================== Helpers ====================

    /** 安全记录 —— try-catch 包裹，不影响主业务 */
    private void safeRecord(Runnable action) {
        try {
            action.run();
        } catch (Exception e) {
            log.warn("[ObservabilityMetrics] Failed to record metric: errorType={}",
                    e.getClass().getSimpleName());
        }
    }
}
