package com.mobileagent.app.observability.rag;

import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.rag.RagConstants;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/**
 * RAG 指标门面的受治理目录接线测试（RUN-006 / RUN-007 / RUN-008）。
 *
 * <p>设计 v1.1 §7.1 把「操作记录」与「结果判定」拆开之后，本类钉住三条边界：
 * <ol>
 *   <li>检索<b>操作</b>不得顺手产生命中率样本 —— 那是 {@code RagPipeline} 的职责。
 *       若两处都记，同一次业务调用会产生两个口径不同的样本，QLT-011 的分母随之失真；</li>
 *   <li>RUN-006 / RUN-007 / RUN-008 的受控标签必须<b>齐全且取值受控</b>（仅写一个
 *       {@code vector_store} 不足以让仪表盘按索引/查询类型下钻）；</li>
 *   <li>耗时分位数不得因「先转整数毫秒」而把 {@code <1ms} 压成 {@code 0}（MET-003）——
 *       本地精排常在亚毫秒完成，一旦归零，这项指标在观测后端恒为 0。</li>
 * </ol>
 */
class RagMetricsGovernedCatalogTest {

    private static final String COLLECTION = "demo-product-catalog-v1";
    private static final String VECTOR_STORE = "simple";
    private static final String RERANK_MODEL = "local-product-metadata-v1";

    /** 0.5ms —— 亚毫秒样本，用来证明纳秒精度没有被整数毫秒吃掉。 */
    private static final Duration SUB_MILLI = Duration.ofNanos(500_000L);

    private final MetricsRegistry metricsRegistry = mock(MetricsRegistry.class);
    private final RagMetrics ragMetrics = new RagMetrics(metricsRegistry);

    @Test
    @DisplayName("MET-001 检索操作按 RUN-006 口径记录，四个受控标签齐全")
    void retrievalUsesGovernedRun006IdentityWithAllControlledTags() {
        ragMetrics.recordRetrieval(SUB_MILLI, 8, 3, VECTOR_STORE,
                RagConstants.TAG_COLLECTION, COLLECTION,
                RagConstants.TAG_RETRIEVER, VECTOR_STORE);

        verify(metricsRegistry).recordCatalogDuration(
                "RUN-006", SUB_MILLI,
                "vector_store", VECTOR_STORE,
                "index", COLLECTION,
                "top_k", "8",
                "query_type", "text");
    }

    @Test
    @DisplayName("MET-002 精排操作按 RUN-007 口径记录，rerank_model/top_k/candidate_count 齐全")
    void rerankUsesGovernedRun007IdentityWithAllControlledTags() {
        ragMetrics.recordRerank(SUB_MILLI, 0.8, 3, 8,
                RagConstants.TAG_COLLECTION, COLLECTION,
                RagConstants.TAG_RERANKER, RERANK_MODEL);

        verify(metricsRegistry).recordCatalogDuration(
                "RUN-007", SUB_MILLI,
                "rerank_model", RERANK_MODEL,
                "top_k", "3",
                "candidate_count", "8");
    }

    @Test
    @DisplayName("MET-003 亚毫秒耗时以纳秒精度落库，绝不被截断成 0ms")
    void subMillisecondLatencyKeepsNanoPrecision() {
        ragMetrics.recordRetrieval(SUB_MILLI, 8, 3, VECTOR_STORE,
                RagConstants.TAG_COLLECTION, COLLECTION,
                RagConstants.TAG_RETRIEVER, VECTOR_STORE);
        ragMetrics.recordRerank(SUB_MILLI, 0.8, 3, 8,
                RagConstants.TAG_COLLECTION, COLLECTION,
                RagConstants.TAG_RERANKER, RERANK_MODEL);

        // 原始 Timer 走 Duration 入参，Micrometer 内部按纳秒保存
        verify(metricsRegistry).recordTimer(
                RagConstants.METRIC_RETRIEVAL_LATENCY, SUB_MILLI,
                RagConstants.TAG_COLLECTION, COLLECTION,
                RagConstants.TAG_RETRIEVER, VECTOR_STORE);
        verify(metricsRegistry).recordTimer(
                RagConstants.METRIC_RERANK_LATENCY, SUB_MILLI,
                RagConstants.TAG_COLLECTION, COLLECTION,
                RagConstants.TAG_RERANKER, RERANK_MODEL);

        // 且不得出现「0ms」这类被截断的样本
        verify(metricsRegistry, never()).recordCatalogDuration(
                "RUN-006", Duration.ZERO,
                "vector_store", VECTOR_STORE,
                "index", COLLECTION,
                "top_k", "8",
                "query_type", "text");
    }

    @Test
    @DisplayName("MET-007 指标标签不含查询原文、产品名/编码、会话与追踪标识")
    void metricTagsNeverCarrySensitiveOrHighCardinalityValues() {
        String query = "稳利宝的收益率是多少";
        String productCode = "P0001234";
        String sessionId = "sess-secret-0001";
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";

        ragMetrics.recordRetrieval(SUB_MILLI, 8, 3, VECTOR_STORE,
                RagConstants.TAG_COLLECTION, COLLECTION,
                RagConstants.TAG_RETRIEVER, VECTOR_STORE);

        // varargs 位置必须捕获整个数组（Mockito 官方做法），逐个 capture 元素会匹配不上
        ArgumentCaptor<String[]> captured = ArgumentCaptor.forClass(String[].class);
        verify(metricsRegistry).recordCatalogDuration(eq("RUN-006"), eq(SUB_MILLI), captured.capture());

        assertThat(captured.getValue())
                .doesNotContain(query, productCode, sessionId, traceId)
                .doesNotContain("product_name", "product_code", "session_id", "turn_id", "trace_id");
    }

    @Test
    @DisplayName("hit_rate 由独立入口记录，且带受控 collection 标签")
    void hitRateIsRecordedByItsOwnEntryPoint() {
        ragMetrics.recordHitRate(0.0, RagConstants.TAG_COLLECTION, COLLECTION);

        verify(metricsRegistry).recordSummary(
                RagConstants.METRIC_RETRIEVAL_HIT_RATE, 0.0,
                RagConstants.TAG_COLLECTION, COLLECTION);
    }

    @Test
    @DisplayName("检索操作不产生命中率样本（QLT-011 分母只允许一处来源）")
    void retrievalOperationDoesNotEmitHitSample() {
        ragMetrics.recordRetrieval(SUB_MILLI, 8, 3, VECTOR_STORE,
                RagConstants.TAG_COLLECTION, COLLECTION,
                RagConstants.TAG_RETRIEVER, VECTOR_STORE);

        verify(metricsRegistry, never()).recordSummary(
                eq(RagConstants.METRIC_RETRIEVAL_HIT_RATE), anyDouble(),
                eq(RagConstants.TAG_COLLECTION), eq(COLLECTION));
    }

    @Test
    @DisplayName("MET-007b 未传受控名时兜底为 unknown，不把空串写进标签")
    void blankStoreNameFallsBackToUnknown() {
        ragMetrics.recordRetrieval(SUB_MILLI, 8, 3, "  ",
                RagConstants.TAG_COLLECTION, COLLECTION,
                RagConstants.TAG_RETRIEVER, "   ");

        // 受控标签必须是稳定的低基数值，空白一律收敛为 unknown
        verify(metricsRegistry).recordCatalogDuration(
                "RUN-006", SUB_MILLI,
                "vector_store", "unknown",
                "index", COLLECTION,
                "top_k", "8",
                "query_type", "text");
    }

    @Test
    @DisplayName("MET-001b 检索文档数按摘要记录，标签与 RUN-006 一致")
    void retrievalRecordsDocumentCountSummary() {
        ragMetrics.recordRetrieval(SUB_MILLI, 8, 3, VECTOR_STORE,
                RagConstants.TAG_COLLECTION, COLLECTION,
                RagConstants.TAG_RETRIEVER, VECTOR_STORE);

        verify(metricsRegistry).recordSummary(
                RagConstants.METRIC_RETRIEVAL_DOCUMENTS, 3,
                RagConstants.TAG_COLLECTION, COLLECTION,
                RagConstants.TAG_RETRIEVER, VECTOR_STORE);
    }

    @Test
    @DisplayName("MET-002b Top-K 相关性按摘要记录，精排不产生 hit 样本")
    void rerankRecordsRelevanceSummary() {
        ragMetrics.recordRerank(SUB_MILLI, 0.75, 3, 8,
                RagConstants.TAG_COLLECTION, COLLECTION,
                RagConstants.TAG_RERANKER, RERANK_MODEL);

        verify(metricsRegistry).recordSummary(
                RagConstants.METRIC_TOPK_RELEVANCE, 0.75,
                RagConstants.TAG_COLLECTION, COLLECTION,
                RagConstants.TAG_RERANKER, RERANK_MODEL);
        verify(metricsRegistry, never()).recordSummary(
                eq(RagConstants.METRIC_RETRIEVAL_HIT_RATE), anyDouble(),
                eq(RagConstants.TAG_COLLECTION), eq(COLLECTION));
    }

    @Test
    @DisplayName("MET-008 端到端检索耗时按 RUN-008 口径记录，top_k/candidate_count 齐全")
    void retrievalTotalUsesGovernedRun008IdentityWithAllControlledTags() {
        ragMetrics.recordRetrievalTotalDuration(SUB_MILLI, 3, 8);

        // RUN-008 的受控标签恰好是两个（与 RUN-007 同源口径），
        // 多写一个未登记标签会被目录治理整条丢弃 —— 少写则大屏无法下钻。
        verify(metricsRegistry).recordCatalogDuration(
                "RUN-008", SUB_MILLI,
                "top_k", "3",
                "candidate_count", "8");
    }

    @Test
    @DisplayName("MET-008b 端到端耗时保留纳秒精度，不产生被截断的 0ms 样本")
    void retrievalTotalKeepsNanoPrecision() {
        ragMetrics.recordRetrievalTotalDuration(SUB_MILLI, 3, 8);

        verify(metricsRegistry, never()).recordCatalogDuration(
                "RUN-008", Duration.ZERO,
                "top_k", "3",
                "candidate_count", "8");
    }

    @Test
    @DisplayName("MET-008c RUN-008 与分段指标互不冒充：记端到端不会顺带产生 RUN-006/RUN-007 样本")
    void retrievalTotalDoesNotEmitSegmentSamples() {
        ragMetrics.recordRetrievalTotalDuration(SUB_MILLI, 3, 8);

        // 「两段相加 / 取平均」都得不到这个数字，反向也不该由它顶替分段口径 ——
        // 一旦互相冒充，观测后端会出现一个从未真实发生的耗时。
        // verifyNoMoreInteractions 比"逐个 never() 校验指标 ID"更强：
        // 它不依赖 varargs 的实参个数，任何多出来的调用都会被抓到。
        verify(metricsRegistry).recordCatalogDuration(
                "RUN-008", SUB_MILLI,
                "top_k", "3",
                "candidate_count", "8");
        verifyNoMoreInteractions(metricsRegistry);
    }

    @Test
    @DisplayName("MET-006 错误计数带受控 error_type，不导出异常消息")
    void errorCountersCarryControlledErrorTypeOnly() {
        ragMetrics.recordRetrievalError(VECTOR_STORE, "IllegalStateException");
        ragMetrics.recordRerankError(RERANK_MODEL, "TimeoutException");

        verify(metricsRegistry).recordCounter(
                RagConstants.METRIC_RETRIEVAL_ERROR,
                RagConstants.TAG_RETRIEVER, VECTOR_STORE,
                RagConstants.TAG_ERROR_TYPE, "IllegalStateException");
        verify(metricsRegistry).recordCounter(
                RagConstants.METRIC_RERANK_ERROR,
                RagConstants.TAG_RERANKER, RERANK_MODEL,
                RagConstants.TAG_ERROR_TYPE, "TimeoutException");
    }
}
