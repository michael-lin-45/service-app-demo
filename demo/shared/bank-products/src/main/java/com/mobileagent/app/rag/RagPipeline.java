package com.mobileagent.app.rag;

import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RAG 编排器：检索 → 精排 → <b>唯一命中判定</b>（设计 v1.1 §5.3）。
 *
 * <p>持有<b>已装饰</b>的 {@link DocumentRetriever} / {@link ReRanker}（由观测层套好埋点装饰器），
 * 业务方仅依赖本类，零感知埋点。
 *
 * <h3>为什么命中共判定必须收敛到这里</h3>
 * <p>改造前 {@code ObsDocumentRetriever} 与 {@code RagPipeline} 各算一次 hit：
 * 装饰器按"最佳向量分 ≥ 阈值"记一个样本，编排器再按自己的口径记一个。同一次业务调用
 * 因此可能产生两个样本，且两者口径不同 —— QLT-011（空结果率）的分母就再也说不清了。
 * 现在职责被切成两半：
 * <ul>
 *   <li><b>操作记录</b>（装饰器）：耗时、返回文档数 —— 只描述"做了什么"；</li>
 *   <li><b>结果判定</b>（本类）：{@code HIT|EMPTY|ERROR} —— 只描述"结论是什么"，每轮恰好一次。</li>
 * </ul>
 *
 * <h3>判定规则</h3>
 * <ol>
 *   <li>精排结果中有任意文档带目录实体级 {@code match_type}（编码/规范名/别名）→ {@code HIT}。
 *       理由：目录里登记过的产品是<b>已知事实</b>，不该由向量分决定它算不算命中；</li>
 *   <li>否则看精排后最佳向量分是否达到 {@code minScore}；</li>
 *   <li>两者都不满足 → {@code EMPTY}；</li>
 *   <li>检索或精排抛异常 → {@code ERROR}，<b>不向业务抛出</b>。</li>
 * </ol>
 *
 * <h3>异常为什么不外抛</h3>
 * <p>设计 §6.3 的降级矩阵把"Provider 故障"定义为业务受控回退（目录结构化事实兜底），
 * 而不是调用方的编程错误。同时 {@code ERROR} 必须<b>进入 QLT-011 分母</b>（记 hit=0）——
 * 若异常直接抛出，分母会只剩成功请求，"空结果率"将因 Provider 越不稳定而越好看。
 *
 * <p>本类不侵入既有 Agent 链路，可独立经诊断端点验证，也可由业务方在真实 RAG 问答链路中插入。
 */
@Slf4j
public class RagPipeline {

    private final DocumentRetriever retriever;
    private final ReRanker reranker;

    /** 无实体证据时，精排后最佳向量分达到该值才判 HIT。 */
    private final double minScore;

    /** 知识版本，随结果一起返回，便于下游标注"依据来自哪一版目录"。 */
    private final String knowledgeVersion;

    /** 结果记录端口；允许为 {@code null}（单元测试可只关心返回值）。 */
    private final RagOutcomeRecorder outcomeRecorder;

    /**
     * @param retriever         检索器（通常已被观测装饰器包裹）
     * @param reranker          精排器（通常已被观测装饰器包裹）
     * @param minScore          向量分命中阈值，{@code [0,1]}
     * @param knowledgeVersion  知识版本（如 {@code product-catalog-v1}），可为 {@code null}
     * @param outcomeRecorder   结果记录端口，可为 {@code null}
     */
    public RagPipeline(DocumentRetriever retriever, ReRanker reranker, double minScore,
                       String knowledgeVersion, RagOutcomeRecorder outcomeRecorder) {
        if (retriever == null || reranker == null) {
            throw new IllegalArgumentException("retriever / reranker must not be null");
        }
        if (Double.isNaN(minScore) || minScore < 0.0 || minScore > 1.0) {
            throw new IllegalArgumentException("minScore must be within [0.0, 1.0], actual=" + minScore);
        }
        this.retriever = retriever;
        this.reranker = reranker;
        this.minScore = minScore;
        this.knowledgeVersion = knowledgeVersion;
        this.outcomeRecorder = outcomeRecorder;
    }

    /**
     * 执行一次「检索 → 精排 → 判定」。
     *
     * @param query      用户查询
     * @param candidateK 向量召回候选数上限，必须 ≥ 1 且 ≥ {@code topK}
     * @param topK       精排后返回数量上限，必须 ≥ 1
     * @return 端到端结果；异常路径返回 {@code outcome=ERROR} 的结果而非抛出
     * @throws IllegalArgumentException 当 {@code candidateK} / {@code topK} 非法时
     *         （设计 RET-006：拒绝非法参数，<b>不自动交换</b>）
     */
    public RagRetrieveResult retrieveAndRerank(String query, int candidateK, int topK) {
        validateK(candidateK, topK);

        long start = System.nanoTime();

        List<RagDocument> finalDocs = List.of();
        int candidateCount = 0;
        RagOutcome outcome;
        String errorType = null;

        try {
            List<RagDocument> candidates = retriever.retrieve(query, candidateK);
            candidateCount = (candidates == null) ? 0 : candidates.size();
            // No model request means no RAG:rerank span or RUN-007 latency sample.
            List<RagDocument> reranked = candidateCount == 0
                    ? List.of() : reranker.rerank(query, candidates, topK);
            finalDocs = (reranked == null) ? List.of() : reranked;
            outcome = classify(finalDocs);
        } catch (Exception e) {
            // 受控回退分支，不是编程错误：不抛出，但必须留下 ERROR 样本。
            outcome = RagOutcome.ERROR;
            errorType = e.getClass().getSimpleName();
            log.warn("[RagPipeline] retrieve/rerank failed, falling back: errorType={}", errorType);
        }

        Duration latency = Duration.ofNanos(System.nanoTime() - start);

        // 每轮恰好一次 —— 成功、空结果、异常三条路径都在此汇合（MET-005 / MET-006）。
        recordOutcome(outcome, latency, candidateCount, topK);

        Map<String, Object> diagnostics = new LinkedHashMap<>();
        diagnostics.put("candidateK", candidateK);
        diagnostics.put("topK", topK);
        if (errorType != null) {
            diagnostics.put("error_type", errorType);
        }

        return RagRetrieveResult.builder()
                .query(query)
                .requestedTopK(topK)
                .candidateK(candidateK)
                .documents(finalDocs)
                .candidateCount(candidateCount)
                .retrievedCount(finalDocs.size())
                .outcome(outcome)
                .knowledgeVersion(knowledgeVersion)
                .topKRelevance(averageTopK(finalDocs, topK))
                // 展示值由 outcome 派生，保证"判定只有一处来源"。
                .retrievalHitRate(outcome.hitSample())
                .totalLatencyMs(latency.toMillis())
                .diagnostics(diagnostics)
                .build();
    }

    // ==================== 判定 ====================

    private RagOutcome classify(List<RagDocument> docs) {
        if (docs == null || docs.isEmpty()) {
            return RagOutcome.EMPTY;
        }
        for (RagDocument d : docs) {
            if (d != null && MatchType.of(d.getMetadata()).isCatalogEntityHit()) {
                return RagOutcome.HIT;
            }
        }
        return bestScore(docs) >= minScore ? RagOutcome.HIT : RagOutcome.EMPTY;
    }

    private void recordOutcome(RagOutcome outcome, Duration latency, int candidateCount, int topK) {
        if (outcomeRecorder == null) {
            return;
        }
        try {
            outcomeRecorder.recordOutcome(outcome, latency, candidateCount, topK);
        } catch (Exception e) {
            // 记录失败绝不能影响业务回答。
            log.warn("[RagPipeline] outcome recording failed: errorType={}", e.getClass().getSimpleName());
        }
    }

    private void validateK(int candidateK, int topK) {
        if (candidateK < 1) {
            throw new IllegalArgumentException("candidateK must be >= 1, actual=" + candidateK);
        }
        if (topK < 1) {
            throw new IllegalArgumentException("topK must be >= 1, actual=" + topK);
        }
        if (candidateK < topK) {
            throw new IllegalArgumentException(
                    "candidateK must be greater than or equal to topK (candidateK=" + candidateK
                            + ", topK=" + topK + ")");
        }
    }

    // ==================== 摘要 ====================

    /** 取前 k 篇文档分数的均值（归一化到 0..1） */
    private double averageTopK(List<RagDocument> docs, int topK) {
        if (docs == null || docs.isEmpty() || topK <= 0) {
            return 0.0;
        }
        int n = Math.min(topK, docs.size());
        double sum = 0.0;
        int count = 0;
        for (int i = 0; i < n; i++) {
            RagDocument d = docs.get(i);
            if (d != null) {
                sum += clamp01(d.getScore());
                count++;
            }
        }
        return count > 0 ? sum / count : 0.0;
    }

    /** 取候选集最高相关性分 */
    private double bestScore(List<RagDocument> docs) {
        double best = 0.0;
        if (docs != null) {
            for (RagDocument d : docs) {
                if (d != null && d.getScore() > best) {
                    best = d.getScore();
                }
            }
        }
        return best;
    }

    private double clamp01(double x) {
        return Math.max(0.0, Math.min(1.0, x));
    }
}
