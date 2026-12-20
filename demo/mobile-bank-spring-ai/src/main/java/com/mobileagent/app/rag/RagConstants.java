package com.mobileagent.app.rag;

/**
 * RAG 埋点层共享常量。
 *
 * <p>固化指标名、Tag Key、默认集合名、相关性阈值、OTel Tracer / Span 命名等，避免散落硬编码。
 *
 * <p>指标最终名 = {@code deepflux.} + 下表（由 {@link com.mobileagent.app.observability.MetricsRegistry}
 * 自动补齐前缀），与存量 {@code agent.* / llm.* / gen_ai.*} 指标隔离。
 */
public final class RagConstants {

    private RagConstants() {
        // 工具类，禁止实例化
    }

    // ───────────────────────── 指标名（最终 = deepflux. + 下表） ─────────────────────────

    /** 检索延迟（Timer / Histogram，tag: collection, retriever） */
    public static final String METRIC_RETRIEVAL_LATENCY = "rag.retrieval.latency";

    /** 检索返回文档数（DistributionSummary，tag: collection, retriever；取均值 = 平均召回文档数） */
    public static final String METRIC_RETRIEVAL_DOCUMENTS = "rag.retrieval.documents";

    /** 检索命中率（DistributionSummary，二值 0/1，tag: collection, retriever；下游均值即命中率） */
    public static final String METRIC_RETRIEVAL_HIT_RATE = "rag.retrieval.hit_rate";

    /** 重排延迟（Timer / Histogram，tag: collection, reranker） */
    public static final String METRIC_RERANK_LATENCY = "rag.rerank.latency";

    /** Top-K 相关性（DistributionSummary，0..1，tag: collection, reranker） */
    public static final String METRIC_TOPK_RELEVANCE = "rag.topk.relevance";

    /** 检索异常计数（Counter，防御，tag: retriever, error_type；镜像 llm.error.count） */
    public static final String METRIC_RETRIEVAL_ERROR = "rag.retrieval.error";

    /** 重排异常计数（Counter，防御，tag: reranker, error_type） */
    public static final String METRIC_RERANK_ERROR = "rag.rerank.error";

    // ───────────────────────── Tag Key（低基数，符合 §2.4 预算） ─────────────────────────

    public static final String TAG_COLLECTION = "collection";
    public static final String TAG_RETRIEVER = "retriever";
    public static final String TAG_RERANKER = "reranker";
    public static final String TAG_ERROR_TYPE = "error_type";

    // RUN-006 / RUN-007 的受治理目录标签（与 metric-catalog-v1.yaml 的 allowed_tags 对齐）。
    // 只写 collection 不足以让仪表盘按索引与检索器下钻，故按设计 §7.1 补齐。
    public static final String TAG_VECTOR_STORE = "vector_store";
    public static final String TAG_RERANK_MODEL = "rerank_model";
    public static final String TAG_INDEX = "index";
    public static final String TAG_TOP_K = "top_k";
    public static final String TAG_CANDIDATE_COUNT = "candidate_count";
    public static final String TAG_QUERY_TYPE = "query_type";

    /** RUN-006 受控标签 {@code query_type} 的取值：本轮只做文本查询（设计 §7.1）。 */
    public static final String QUERY_TYPE_TEXT = "text";

    /** 受控标签值为空时的兜底 —— 空串会让标签基数出现一个无意义的取值。 */
    public static final String UNKNOWN_TAG_VALUE = "unknown";

    // ───────────────────────── 默认值 ─────────────────────────

    /**
     * 诊断端点所用参考语料的集合名。
     *
     * <p><b>业务链路不得使用本常量</b>：业务索引名由 {@code rag.index-name} 配置驱动
     * （当前为 {@code demo-product-catalog-v1}）。此前装饰器把它硬编码成业务 collection，
     * 导致 RUN-006/RUN-007 的受控标签值长期为 {@code reference-corpus}；
     * 同族两个 collection 标签来自两套来源（一个配置、一个硬编码），是典型的"改一处漏一处"。
     */
    public static final String DEFAULT_COLLECTION = "reference-corpus";

    /** 诊断端点（最小参考实现）在 RUN-006 上登记的 {@code vector_store} 受控值。 */
    public static final String REFERENCE_VECTOR_STORE = "minimal-reference";

    /** 重排 metadata 中用于加权的优先级键名 */
    public static final String METADATA_PRIORITY_KEY = "priority";

    // ───────────────────────── OTel Tracer / Span 命名 ─────────────────────────

    /** OTel Tracer 名 */
    public static final String TRACER_NAME = "obs-rag";

    /** 检索 Span 名 */
    public static final String SPAN_RETRIEVE = "RAG:retrieve";

    /** 重排 Span 名 */
    public static final String SPAN_RERANK = "RAG:rerank";

    /** 业务上下文缺失时的兜底层级（确保 Span 始终带 agent.layer，不退化） */
    public static final String DEFAULT_AGENT_LAYER = "RAG";

    /** query 写入 Span 属性前的截断长度（与 ObsChatModel 一致，<=2000 字符） */
    public static final int SPAN_QUERY_MAX_LENGTH = 2000;
}
