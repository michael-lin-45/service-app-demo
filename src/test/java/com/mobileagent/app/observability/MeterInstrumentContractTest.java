package com.mobileagent.app.observability;

import com.mobileagent.app.observability.metrics.MetricCatalog;
import com.mobileagent.app.observability.metrics.MetricCatalogLoader;
import com.mobileagent.app.observability.metrics.MetricRecorder;
import com.mobileagent.app.observability.metrics.MicrometerMetricRecorder;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * otelcol prometheusexporter 噪音治理契约（2026-09-14）。
 *
 * <p>prometheusexporter 按 <b>instrument 名</b>粒度保存 description 与聚合类型，
 * 因此「同一个名字被多处注册」时必须满足两条硬约束，否则每轮采集都会刷噪音：</p>
 * <ol>
 *   <li>所有注册的 {@code description} 必须逐字一致 —— 否则打
 *       {@code Instrument description conflict, using existing}（INFO）；</li>
 *   <li>所有注册的<b>聚合类型</b>必须一致 —— 否则打
 *       {@code failed to convert metric ...: instrument type conflict}（ERROR），
 *       且<b>先到者定类型、后到者整类被丢弃</b>。</li>
 * </ol>
 *
 * <p>本测试同时守住 0914 的实修：{@code gen_ai.client.operation.duration} 曾同时被
 * 遗留声明（{@code publishPercentiles} → SUMMARY）与受治理目录 RUN-005
 * （{@code publishPercentileHistogram} → HISTOGRAM）注册，SUMMARY 因启动期先注册而胜出，
 * 导致直方图桶全丢（现象：分位/耗时类查询拿不到数据）。现该 instrument 由目录独占。</p>
 */
class MeterInstrumentContractTest {

    private SimpleMeterRegistry registry;
    private ObservabilityMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        MetricCatalog catalog = new MetricCatalogLoader().load(
                new ClassPathResource("observability/metric-catalog-v1.yaml"));
        MetricRecorder recorder = new MicrometerMetricRecorder(registry, catalog, true);
        metrics = new ObservabilityMetrics(registry, new MetricsRegistry(registry, recorder));
        metrics.init();
    }

    /**
     * 把「静态声明 + 各条动态注册路径」都跑一遍，制造出全部同名多注册场景。
     */
    private void exerciseAllRegistrationPaths() {
        // 静态计数器
        metrics.recordRouterHit();
        metrics.recordRouterLlmFallback();
        metrics.recordRouterFail();
        metrics.recordStateTransitionFollow();
        metrics.recordStateTransitionSwitch();
        metrics.recordStateTransitionResume();
        metrics.recordWorkflowInterrupt();
        metrics.recordSessionCompleted();
        metrics.recordBusinessSuccess();
        metrics.recordBusinessFail();
        metrics.recordRewriteTotal();

        // 动态路径（同名、不同 tag 组合）
        metrics.recordRouterDecision("L1", "hit", "CHAT");
        metrics.recordRouterDecision("L1", "llm_fallback", "WEALTH");
        metrics.recordWorkflowDuration("WEALTH", "wealthGraph", 120);
        metrics.recordWorkflowInterrupt("WEALTH", "confirmNode");
        metrics.recordSessionCompleted("WEALTH", "success");
        metrics.recordBusinessOutcome("WEALTH", "success");
        metrics.recordRewriteAccuracy("pass", "WEALTH");
        metrics.recordToolCallCount("MCP:demo", "success");
        metrics.recordToolCallDuration("MCP:demo", 42);
        metrics.recordToolCallDuration("MCP:demo", 43, Map.of("category", "mcp"));
        metrics.stopTimer(metrics.startTimer(), "agent.workflow.execution.duration",
                "intent", "WEALTH");
        metrics.stopTimer(metrics.startTimer(), "agent.unknown.dynamic.meter");
        metrics.recordIntentAccuracy("correct", "WEALTH", "WEALTH");
        metrics.recordL1Call("rewrite", "WEALTH");
        metrics.recordReroute("WEALTH");
        metrics.recordSkillOutcome("demoSkill", "success");
    }

    /**
     * Micrometer 为带百分位配置的 Timer / DistributionSummary 额外注册的派生 meter 后缀
     * （例如 {@code agent.rewrite.accuracy.percentile}）。
     *
     * <p>这些派生 meter 的 description <b>恒为 null</b>，是 Micrometer 的固有行为；
     * otelcol 的冲突判定只针对<b>主 instrument 名</b>，所以校验 description 时
     * 必须把它们排除，否则断言永远为红。</p>
     *
     * <p>注意：<b>不要</b>把 {@code .count} / {@code .sum} 塞进来 —— 本仓有
     * {@code agent.tool.call.count}、{@code agent.reroute.count} 等真实 instrument
     * 以 {@code .count} 结尾，误滤会让它们逃过校验。</p>
     */
    private static final List<String> DERIVED_METER_SUFFIXES =
            List.of(".percentile", ".histogram", ".bucket");

    /** 是否为 Micrometer 附生的派生 meter（非主 instrument，不参与 description 契约）。 */
    private static boolean isDerivedMeter(Meter.Id id) {
        return DERIVED_METER_SUFFIXES.stream().anyMatch(id.getName()::endsWith);
    }

    @Test
    void sameInstrumentNameNeverCarriesDifferentDescriptions() {
        exerciseAllRegistrationPaths();

        Map<String, Set<String>> descriptionsByName = registry.getMeters().stream()
                .map(Meter::getId)
                .filter(id -> !isDerivedMeter(id))
                .collect(Collectors.groupingBy(
                        Meter.Id::getName,
                        Collectors.mapping(id -> String.valueOf(id.getDescription()),
                                Collectors.toSet())));

        List<String> conflicts = descriptionsByName.entrySet().stream()
                .filter(entry -> entry.getValue().size() > 1)
                .map(entry -> entry.getKey() + " -> " + entry.getValue())
                .sorted()
                .toList();

        assertThat(conflicts)
                .as("同名 instrument 只能有一个 description，否则 otelcol 每轮刷 description conflict")
                .isEmpty();
    }

    @Test
    void everyInstrumentCarriesANonBlankDescription() {
        exerciseAllRegistrationPaths();

        List<String> blank = registry.getMeters().stream()
                .map(Meter::getId)
                .filter(id -> !isDerivedMeter(id))
                .filter(id -> id.getDescription() == null || id.getDescription().isBlank())
                .map(Meter.Id::getName)
                .distinct()
                .sorted()
                .toList();

        assertThat(blank)
                .as("主 instrument 的空 description 一旦与静态声明撞名，就会产出 dropped='' 型冲突")
                .isEmpty();
    }

    @Test
    void governedGenAiDurationIsNotPreRegisteredByLegacyPath() {
        exerciseAllRegistrationPaths();

        assertThat(registry.find("gen_ai.client.operation.duration").meters())
                .as("该 instrument 只能由受治理目录（RUN-005）注册；"
                        + "遗留的 publishPercentiles 声明会以 SUMMARY 抢先占位并丢掉 HISTOGRAM")
                .isEmpty();
    }

    @Test
    void governedGenAiDurationKeepsHistogramBuckets() {
        metrics.recordCatalogDuration("RUN-005", 120, "model", "qwen-max", "modality", "text");

        Collection<Meter> meters = registry.find("gen_ai.client.operation.duration").meters();
        assertThat(meters)
                .as("受治理通道应恰好注册一个 gen_ai.client.operation.duration")
                .hasSize(1);

        Timer timer = (Timer) meters.iterator().next();
        assertThat(timer.takeSnapshot().histogramCounts())
                .as("必须是 Histogram（桶存在），否则后端 P95 / TTFT 分位恒为 0")
                .isNotEmpty();
        assertThat(timer.getId().getDescription()).isNotBlank();
    }

    @Test
    void sharedTokenInstrumentUsesOnePhysicalDescriptionForInputAndOutput() {
        metrics.recordCatalogCounter("RUN-011", 11, "model", "qwen-max");
        metrics.recordCatalogCounter("RUN-012", 7, "model", "qwen-max");

        Map<String, Set<String>> descriptions = registry.getMeters().stream()
                .map(Meter::getId)
                .filter(id -> id.getName().equals("gen_ai.client.token.usage"))
                .collect(Collectors.groupingBy(
                        Meter.Id::getName,
                        Collectors.mapping(id -> String.valueOf(id.getDescription()), Collectors.toSet())));

        assertThat(descriptions.get("gen_ai.client.token.usage"))
                .as("RUN-011/RUN-012 share one physical Instrument and must have one description")
                .hasSize(1);
    }
}
