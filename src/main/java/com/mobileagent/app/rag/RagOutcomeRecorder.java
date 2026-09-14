package com.mobileagent.app.rag;

import java.time.Duration;

/**
 * RAG 结果记录端口（设计 v1.1 §5.3 的"判定与记录分离"）。
 *
 * <p><b>为什么需要这个端口</b>：命中判定收敛到 {@link RagPipeline} 之后，它需要一个出口把
 * "本轮是 HIT/EMPTY/ERROR"落成指标样本。但 {@code RagPipeline} 属于
 * {@code com.mobileagent.app.rag} 核心包，而指标门面 {@code RagMetrics} 属于观测包 ——
 * 直接依赖会形成 {@code app.rag → observability.rag} 的反向依赖，与设计 §3.1 的
 * 目标边界（{@code observability} 实现核心端口）相反。
 *
 * <p>故此处只声明端口，由 {@code observability.rag} 提供实现。
 * 这与既有 {@code RagDocumentSource}（核心端口 + 适配器实现）是同一套做法。
 *
 * <p>实现方<b>必须容忍异常</b>：记录失败绝不能影响业务回答（既有 {@code RagMetrics}
 * 的 {@code safeRecord} 已保证这一点）。
 */
@FunctionalInterface
public interface RagOutcomeRecorder {

    /**
     * 记录一次 RAG 检索的最终判定结果。
     *
     * <p>调用方（{@link RagPipeline}）保证<b>每轮业务恰好调用一次</b>，包括异常路径 ——
     * QLT-011 的分母完整性依赖于此。
     *
     * <p>实现方还需把 {@code latency} 落成受治理指标 RUN-008「知识库检索耗时」的样本：
     * 它是这条链路上唯一一个"整段编排"的真实测量，无法由任何分段耗时推导出来。
     *
     * @param outcome        最终结果，不会为 {@code null}
     * @param latency        端到端检索 + 精排耗时（纳秒精度，未截断为整数毫秒）；RUN-008 的样本值
     * @param candidateCount 进入精排的候选数量
     * @param topK           请求的最终返回数量
     */
    void recordOutcome(RagOutcome outcome, Duration latency, int candidateCount, int topK);
}
