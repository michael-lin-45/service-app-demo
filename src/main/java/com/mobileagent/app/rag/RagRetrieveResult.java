package com.mobileagent.app.rag;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * RAG 端到端结果 DTO（供 {@link RagPipeline} / 诊断端点使用）。
 *
 * <p>聚合一次「检索 → 精排 → 命中判定」的结果与摘要。
 *
 * <p><b>字段职责划分</b>（设计 v1.1 §5.3、§8）：
 * <ul>
 *   <li>{@link #outcome} 是<b>权威判定</b>，由 {@link RagPipeline} 在精排后产生且每轮唯一；</li>
 *   <li>{@link #retrievalHitRate} 只是它的展示用派生值（{@code HIT→1.0, EMPTY/ERROR→0.0}），
 *       保留是为了兼容既有诊断端点响应结构；<b>判定的唯一来源仍是 {@link #outcome}</b>；</li>
 *   <li>{@link #topKRelevance} 为 Top-K 平均相关性，纯展示，不参与任何阈值判定；</li>
 *   <li>真实指标（{@code deepflux.rag.*}）由观测侧装饰器与
 *       {@link RagOutcomeRecorder} 实现落库，本 DTO 不直接接触指标系统。</li>
 * </ul>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagRetrieveResult {

    /** 原始查询 */
    private String query;

    /** 请求的最终返回数量上限 */
    private int requestedTopK;

    /** 请求的候选数量上限（向量召回阶段使用） */
    private int candidateK;

    /** 重排后的最终文档列表（精排序） */
    private List<RagDocument> documents;

    /** 进入精排的候选数量 */
    private int candidateCount;

    /** 最终返回文档数 */
    private int retrievedCount;

    /** 唯一命中判定（{@code HIT|EMPTY|ERROR}）；异常路径也为 {@code ERROR} 而非 {@code null} */
    private RagOutcome outcome;

    /** 知识版本，如 {@code product-catalog-v1} */
    private String knowledgeVersion;

    /** Top-K 平均相关性（0..1，展示用摘要） */
    private double topKRelevance;

    /** 检索命中率的展示值（由 {@link #outcome} 派生；权威来源是 outcome 本身） */
    private double retrievalHitRate;

    /** 端到端总耗时（毫秒，检索 + 精排） */
    private long totalLatencyMs;

    /** 诊断信息（可选，如 collection / candidateK / error_type） */
    private Map<String, Object> diagnostics;
}
