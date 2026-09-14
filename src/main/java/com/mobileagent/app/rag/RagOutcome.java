package com.mobileagent.app.rag;

/**
 * RAG 检索结果状态（设计 v1.1 §5.3、测试方案 §5 冻结接口）。
 *
 * <p>职责边界：本枚举只表达<b>检索链路</b>的收敛结果。
 * <ul>
 *   <li>{@link #HIT} / {@link #EMPTY} / {@link #ERROR} —— 由 {@link RagPipeline} 在精排后<b>统一产生一次</b>，
 *       它们是 QLT-011（空结果率）分子分母的唯一来源；</li>
 *   <li>{@link #FALLBACK_HIT} —— <b>业务层</b>结果（设计 §6.3 降级矩阵）：检索没拿到向量证据，
 *       但 {@code ProductCatalog.find} 命中了目录实体，于是只用结构化目录事实作答。
 *       它由 {@code RagKnowledgeService} 判定，<b>不进</b> QLT-011 的技术命中率样本。</li>
 * </ul>
 */
public enum RagOutcome {

    /** 检索得到可用证据（目录实体命中，或最佳向量分达到阈值）。 */
    HIT,

    /** 检索无有效证据（候选为空，或最佳向量分低于阈值）。 */
    EMPTY,

    /** 检索链路异常（Embedding / 索引 / Provider 故障）。必须进入分母，不得从统计中消失。 */
    ERROR,

    /** 业务层受控回退：检索无向量证据但目录实体命中，仅以目录结构化事实作答。 */
    FALLBACK_HIT;

    /**
     * 本轮 hit-rate 样本值（QLT-011 = 1 - mean(hit_rate)）。
     *
     * <p>只有 {@link #HIT} 记 1；{@link #EMPTY} 与 {@link #ERROR} 都记 0 —— 异常必须与空结果同等计入分母，
     * 否则 Provider 越不稳定、指标反而越好看。
     *
     * @return 1.0 或 0.0
     */
    public double hitSample() {
        return this == HIT ? 1.0 : 0.0;
    }
}
