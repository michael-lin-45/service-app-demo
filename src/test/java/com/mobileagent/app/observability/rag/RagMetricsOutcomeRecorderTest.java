package com.mobileagent.app.observability.rag;

import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.rag.RagConstants;
import com.mobileagent.app.rag.RagOutcome;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link RagMetricsOutcomeRecorder} 的端口落地测试（RUN-008）。
 *
 * <p>这个类曾经把 {@code RagPipeline} 传进来的端到端 {@code latency} <b>整条丢弃</b>，
 * 只留命中率样本。于是"知识库检索耗时"这条链路上就只剩下两个分段耗时，
 * 谁也没测过整段编排。本类钉住这条缝已经补上：
 *
 * <ol>
 *   <li>{@code latency} 必须原样（纳秒精度）落到受治理指标 RUN-008；</li>
 *   <li>落地的受控标签必须与目录 {@code allowed_tags} 逐字一致
 *       （{@code top_k} / {@code candidate_count}）—— 目录治理是 fail-closed 的，
 *       多一个未登记标签整条样本会被丢弃，届时大屏只会显示"暂无数据"；</li>
 *   <li>ERROR 路径也要落 —— 端到端耗时不因这次检索失败而变成"没有发生"。</li>
 * </ol>
 */
class RagMetricsOutcomeRecorderTest {

    private static final String COLLECTION = "demo-product-catalog-v1";

    /**
     * 2.5ms —— 刻意不是整数毫秒，用来证明被落库的是原始 {@link Duration}
     * 而不是先 {@code toMillis()} 再回填的展示值（那样会把 2.5ms 记成 2ms）。
     */
    private static final Duration LATENCY = Duration.ofNanos(2_500_000L);

    private final MetricsRegistry metricsRegistry = mock(MetricsRegistry.class);
    private final RagMetrics ragMetrics = new RagMetrics(metricsRegistry);
    private final RagMetricsOutcomeRecorder recorder =
            new RagMetricsOutcomeRecorder(ragMetrics, COLLECTION);

    @Test
    @DisplayName("RUN-008 端到端耗时由判定阶段落地，受控标签与目录 allowed_tags 一致")
    void outcomeRecordingLandsRun008TotalDuration() {
        recorder.recordOutcome(RagOutcome.HIT, LATENCY, 8, 3);

        verify(metricsRegistry).recordCatalogDuration(
                "RUN-008", LATENCY,
                "top_k", "3",
                "candidate_count", "8");
        // 同一入口仍然只产出一个命中率样本 —— QLT-011 分母的唯一来源。
        verify(metricsRegistry).recordSummary(
                RagConstants.METRIC_RETRIEVAL_HIT_RATE, 1.0,
                RagConstants.TAG_COLLECTION, COLLECTION);
    }

    @Test
    @DisplayName("异常路径（ERROR）同样落地 RUN-008 —— 端到端耗时不为失败样本让路")
    void errorOutcomeStillLandsRun008TotalDuration() {
        recorder.recordOutcome(RagOutcome.ERROR, LATENCY, 0, 3);

        verify(metricsRegistry).recordCatalogDuration(
                "RUN-008", LATENCY,
                "top_k", "3",
                "candidate_count", "0");
    }

    @Test
    @DisplayName("null outcome 直接短路，不产生任何半截样本")
    void nullOutcomeIsIgnored() {
        recorder.recordOutcome(null, LATENCY, 8, 3);

        verifyNoInteractions(metricsRegistry);
    }
}
