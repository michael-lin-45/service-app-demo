package com.mobileagent.app.observability.rag;

import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.rag.RagConstants;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * RAG 指标门面（语义封装层）。
 *
 * <p>封装集中式 {@link MetricsRegistry}，统一 {@code deepflux.rag.*} 命名（最终指标名 =
 * {@code deepflux.rag.retrieval.latency} 等），屏蔽底层 meter 类型细节。装饰器
 * {@link ObsDocumentRetriever} / {@link ObsReRanker} 仅依赖本门面，不直接接触 Micrometer。
 *
 * <p>五项核心指标 + 两项防御性 error Counter：
 * <ul>
 *   <li>{@code rag.retrieval.latency}  — Timer（Histogram，强制分位）</li>
 *   <li>{@code rag.retrieval.documents}— DistributionSummary（文档数，取均值）</li>
 *   <li>{@code rag.retrieval.hit_rate} — DistributionSummary（二值 0/1，取均值即命中率）</li>
 *   <li>{@code rag.rerank.latency}     — Timer（Histogram）</li>
 *   <li>{@code rag.topk.relevance}     — DistributionSummary（Top-K 平均相关性 0..1）</li>
 *   <li>{@code rag.retrieval.error}    — Counter（防御，镜像 llm.error.count）</li>
 *   <li>{@code rag.rerank.error}       — Counter（防御）</li>
 * </ul>
 *
 * <p>受治理目录指标（RUN-006 / RUN-007 / RUN-008）不经 {@code deepflux.*} 命名空间，
 * 而是按稳定指标 ID 交给 {@link MetricsRegistry#recordCatalogDuration} ——
 * 指标名、单位、分桶、允许标签全部由 {@code metric-catalog-v1.yaml} 决定，
 * 一处改动即可让采集侧、查询侧、大屏侧同时对齐。
 *
 * <p>Timer 类指标由 {@link MetricsRegistry#recordTimer} 强制
 * {@code publishPercentileHistogram(true)}，确保可被观测后端 OtlpParser 解析为 Histogram，
 * 否则延迟恒为 0（与 ObsChatModel 注释一致）。
 *
 * <p>所有记录均经 {@link #safeRecord} try/catch 包裹，指标异常绝不抛出，不影响主业务。
 */
@Slf4j
@Component
public class RagMetrics {

    private final MetricsRegistry metricsRegistry;

    public RagMetrics(MetricsRegistry metricsRegistry) {
        this.metricsRegistry = metricsRegistry;
    }

    /**
     * 记录检索<b>操作</b>指标：延迟(Timer) + 文档数(Summary) + RUN-006 受控口径。
     *
     * <p>刻意<b>不</b>在此记录命中率：命中判定已收敛到 {@code RagPipeline}（设计 §5.3）。
     * 若装饰器也记一个 hit 样本，同一次业务调用就会产生两个口径不同的样本，
     * QLT-011（空结果率）的分母随之失真。命中率请走 {@link #recordHitRate(double, String...)}。
     *
     * <p><b>为什么要接收 {@code candidateK}</b>：RUN-006 的受治理标签含 {@code top_k}，
     * 它描述的是"这次向量检索按多少 K 召回"，与 {@code deepflux.rag.retrieval.documents}
     * 记录的实际返回数不是一回事，不能互相顶替。
     *
     * @param latency     检索耗时（<b>纳秒精度</b>，禁止先转整数毫秒）
     * @param candidateK  本次向量召回的候选数上限 → RUN-006 的 {@code top_k}
     * @param docCount    本次检索实际返回文档数
     * @param vectorStore RUN-006 的 {@code vector_store} 受控值（如 {@code simple}）；空白兜底为 unknown
     * @param tags        低基数 tag 对：collection, retriever, ...（key, value 交替）
     */
    public void recordRetrieval(Duration latency, int candidateK, int docCount,
                                String vectorStore, String... tags) {
        safeRecord(() -> {
            metricsRegistry.recordTimer(RagConstants.METRIC_RETRIEVAL_LATENCY, latency, tags);
            metricsRegistry.recordSummary(RagConstants.METRIC_RETRIEVAL_DOCUMENTS, docCount, tags);
        });
        // RUN-006 的 index 就是 collection 本身（索引名/知识版本），
        // 而 vector_store 是另一个维度（向量库实现），两者不可互相顶替 ——
        // 此前的实现把 collection 的值当成 vector_store，等于让一个维度虚设。
        String index = tagValue(tags, RagConstants.TAG_COLLECTION);
        String store = blankToUnknown(vectorStore);
        if (!RagStageTimingHandoff.transferRetrieval(latency, store, index, candidateK)) {
            safeRecord(() -> metricsRegistry.recordCatalogDuration(
                    "RUN-006", latency,
                    RagConstants.TAG_VECTOR_STORE, store,
                    RagConstants.TAG_INDEX, index,
                    RagConstants.TAG_TOP_K, String.valueOf(candidateK),
                    RagConstants.TAG_QUERY_TYPE, RagConstants.QUERY_TYPE_TEXT));
        }
    }

    /**
     * 记录检索<b>结果</b>指标：命中率（二值 0/1 的 Summary，下游取均值即命中率）。
     *
     * <p>唯一调用方是 {@code RagPipeline} 的结果记录端口实现，且每轮业务<b>恰好一次</b>——
     * 包括 ERROR 路径（记 0），否则 Provider 越不稳定、指标反而越好看。
     *
     * @param hitRate 1.0（HIT）或 0.0（EMPTY / ERROR）
     * @param tags    低基数 tag 对：collection, ...   （key, value 交替）
     */
    public void recordHitRate(double hitRate, String... tags) {
        safeRecord(() -> metricsRegistry.recordSummary(
                RagConstants.METRIC_RETRIEVAL_HIT_RATE, hitRate, tags));
    }

    /**
     * 记录重排指标：重排延迟(Timer) + Top-K 相关性(Summary) + RUN-007 受控口径。
     *
     * @param latency      重排耗时（<b>纳秒精度</b>；本地精排常在亚毫秒完成，整数毫秒入口会把它记成 0）
     * @param topKRelevance Top-K 文档平均相关性（0..1）
     * @param topK         精排后保留数量上限 → RUN-007 的 {@code top_k}
     * @param candidateCount 进入精排的候选数 → RUN-007 的 {@code candidate_count}
     * @param tags         低基数 tag 对：collection, reranker, ...（key, value 交替）
     */
    public void recordRerank(Duration latency, double topKRelevance, int topK, int candidateCount,
                             String... tags) {
        safeRecord(() -> {
            metricsRegistry.recordTimer(RagConstants.METRIC_RERANK_LATENCY, latency, tags);
            metricsRegistry.recordSummary(RagConstants.METRIC_TOPK_RELEVANCE, topKRelevance, tags);
        });
        String rerankModel = tagValue(tags, RagConstants.TAG_RERANKER);
        if (!RagStageTimingHandoff.transferRerank(latency, rerankModel, topK, candidateCount)) {
            safeRecord(() -> metricsRegistry.recordCatalogDuration(
                    "RUN-007", latency,
                    RagConstants.TAG_RERANK_MODEL, rerankModel,
                    RagConstants.TAG_TOP_K, String.valueOf(topK),
                    RagConstants.TAG_CANDIDATE_COUNT, String.valueOf(candidateCount)));
        }
    }

    /**
     * 记录「知识库检索耗时」（RUN-008）—— 检索编排<b>端到端</b>的单次真实测量。
     *
     * <p><b>为什么不复用 {@link #recordRetrieval} / {@link #recordRerank} 的样本</b>：
     * 那两项记的是<b>分段</b>操作（向量召回 / 精排），RUN-008 记的是<b>整段</b>编排 ——
     * 它比两段之和还多出编排开销，且采样点、分母、SLO 都不同。
     * 若用"两个分段相加"或"取平均"来冒充，得到的是一个从未真实观测过的数字。
     *
     * <p><b>为什么只有 {@code top_k} / {@code candidate_count} 两个标签</b>：受治理目录给
     * RUN-008 的 {@code allowed_tags} 就是这两个（与 RUN-007 同源口径）。
     * 未登记的标签会被 {@code MicrometerMetricRecorder#resolve} 判 {@code unapproved_tag} 而整条丢弃 ——
     * 这也是为什么本方法不接收 collection / rerank_model 这类在分段指标上才成立的标签。
     *
     * @param latency        端到端耗时（<b>纳秒精度</b>；禁止先转整数毫秒，否则亚毫秒样本归零）
     * @param topK           精排后保留数量上限 → RUN-008 的 {@code top_k}
     * @param candidateCount 进入精排的候选数 → RUN-008 的 {@code candidate_count}
     */
    public void recordRetrievalTotalDuration(Duration latency, int topK, int candidateCount) {
        safeRecord(() -> metricsRegistry.recordCatalogDuration(
                "RUN-008", latency,
                RagConstants.TAG_TOP_K, String.valueOf(topK),
                RagConstants.TAG_CANDIDATE_COUNT, String.valueOf(candidateCount)));
    }

    /**
     * 记录检索异常计数。
     *
     * @param retriever 检索器名（如 minimal-reference）
     * @param errorType 异常简单类名（如 NullPointerException）
     */
    public void recordRetrievalError(String retriever, String errorType) {
        safeRecord(() -> metricsRegistry.recordCounter(RagConstants.METRIC_RETRIEVAL_ERROR,
                RagConstants.TAG_RETRIEVER, retriever,
                RagConstants.TAG_ERROR_TYPE, errorType));
    }

    /**
     * 记录重排异常计数。
     *
     * @param reranker 重排器名（如 minimal-reference）
     * @param errorType 异常简单类名
     */
    public void recordRerankError(String reranker, String errorType) {
        safeRecord(() -> metricsRegistry.recordCounter(RagConstants.METRIC_RERANK_ERROR,
                RagConstants.TAG_RERANKER, reranker,
                RagConstants.TAG_ERROR_TYPE, errorType));
    }

    /** 安全记录 —— try/catch 包裹，不影响主业务 */
    private void safeRecord(Runnable action) {
        try {
            action.run();
        } catch (Exception e) {
            log.warn("[RagMetrics] Failed to record RAG metric: errorType={}",
                    e.getClass().getSimpleName());
        }
    }

    private static String tagValue(String[] tags, String key) {
        if (tags == null) {
            return RagConstants.UNKNOWN_TAG_VALUE;
        }
        for (int index = 0; index + 1 < tags.length; index += 2) {
            if (key.equals(tags[index]) && tags[index + 1] != null && !tags[index + 1].isBlank()) {
                return tags[index + 1];
            }
        }
        return RagConstants.UNKNOWN_TAG_VALUE;
    }

    /** 受控标签值兜底：空串会在标签基数里多出一个无意义取值，统一收敛为 unknown。 */
    private static String blankToUnknown(String value) {
        return (value == null || value.isBlank()) ? RagConstants.UNKNOWN_TAG_VALUE : value.trim();
    }
}
