package com.mobileagent.app.observability.rag;

import com.mobileagent.app.rag.RagConstants;
import com.mobileagent.app.rag.RagOutcome;
import com.mobileagent.app.rag.RagOutcomeRecorder;
import com.mobileagent.app.observability.security.DataClassificationPolicy;
import com.mobileagent.app.observability.security.RedactingObservationHandler;
import com.mobileagent.app.observability.security.RedactionService;
import io.opentelemetry.api.trace.Span;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * {@link RagOutcomeRecorder} 的指标实现 —— 把唯一的命中判定落成 {@code deepflux.rag.retrieval.hit_rate} 样本。
 *
 * <p><b>它在依赖方向中的位置</b>：{@code RagPipeline}（核心包 {@code app.rag}）只依赖端口，
 * 本类位于观测包并实现该端口。这样"业务判定"与"指标上报"解耦，
 * 核心包不会反向依赖观测包（设计 v1.1 §3.1）。
 *
 * <p><b>为什么不把 candidateCount / topK / latency 写进指标标签</b>：
 * 它们是高基数或每轮变化的量，进标签会把时序打散（设计 §7.1 明确禁止）。
 * 这些量经 Span 属性与结果 DTO 呈现，指标侧只保留受控的 {@code collection}。
 *
 * <p><b>例外：RUN-008 需要 latency 本身</b>。上面那条约束针对的是"把值塞进标签"，
 * 而不是"把值记成样本" —— 端到端耗时的<b>数值</b>正是 RUN-008 要的测量结果。
 * 它的受控标签只有 {@code top_k} / {@code candidate_count}（目录 {@code allowed_tags} 已登记），
 * 查询原文、产品编码、会话标识一律不进标签。
 *
 * <p>容错由 {@link RagMetrics} 的 {@code safeRecord} 兜底：指标上报失败绝不影响业务回答。
 */
@Component
public class RagMetricsOutcomeRecorder implements RagOutcomeRecorder {

    /** 受控命中状态属性名（设计 §7.4）。取值即 {@link RagOutcome} 枚举名，无自由文本。 */
    static final String OUTCOME_ATTRIBUTE = "rag.outcome";

    private static final RedactingObservationHandler SAFE_ATTRIBUTES =
            new RedactingObservationHandler(
                    new RedactionService(DataClassificationPolicy.bankDefaults()));

    private final RagMetrics ragMetrics;
    private final String collection;

    /**
     * @param ragMetrics RAG 指标门面
     * @param collection 索引/集合名（受控标签）；用 {@code @Value} 而非 {@code RagProperties} 注入，
     *                   因为本 Bean 需在 {@code rag.enabled=false} 时依然可装配。
     *                   默认值必须与 {@code application.yml} / {@code RagProperties.indexName} 一致
     *                   —— 三处默认值一旦分叉，漏配配置时同一份数据会带上两个不同的 collection 标签。
     */
    public RagMetricsOutcomeRecorder(RagMetrics ragMetrics,
                                     @Value("${rag.index-name:demo-product-catalog-v1}") String collection) {
        if (ragMetrics == null) {
            throw new IllegalArgumentException("ragMetrics must not be null");
        }
        this.ragMetrics = ragMetrics;
        this.collection = (collection == null || collection.isBlank())
                ? RagConstants.UNKNOWN_TAG_VALUE : collection;
    }

    @Override
    public void recordOutcome(RagOutcome outcome, Duration latency, int candidateCount, int topK) {
        if (outcome == null) {
            return;
        }
        // The negotiated Workflow caller records this lookup against its own banking system.
        if (!RagStageTimingHandoff.callerRecordsHitRate()) {
            ragMetrics.recordHitRate(outcome.hitSample(), RagConstants.TAG_COLLECTION, collection);
        }
        // 这个 latency 此前被整条丢弃过。它就是 RUN-008「知识库检索耗时」的原始样本：
        // 由 RagPipeline 从"检索前"计到"精排后"，比两段耗时之和还含编排开销。
        // ERROR 路径同样记录 —— 端到端耗时不因这次检索失败而变成"没有发生"。
        ragMetrics.recordRetrievalTotalDuration(latency, topK, candidateCount);
        annotateOutcomeOnCurrentSpan(outcome);
    }

    /**
     * 把受控命中状态写到当前 Span（设计 §7.4 要求属性含"命中状态"）。
     *
     * <p><b>为什么写"当前 Span"而不是 RAG Span</b>：判定发生在检索与精排<b>都结束之后</b>
     * （{@code RagPipeline#classify}），此刻两个 RAG Span 已经 end，不能再补属性。
     * 而 outcome 本质上是<b>这次节点执行的结论</b>，落在节点 Span 上语义更准确
     * —— 它是"解读节点拿到了什么质量的依据"，不是"某一次检索操作的属性"。
     *
     * <p>取值是受控枚举名（无自由文本），但仍然走 {@link RedactingObservationHandler}
     * 统一治理通道：既享受 fail-closed 白名单的保护，也避免"某一处直写 setAttribute"
     * 被后人当成可绕过的口子照抄。
     */
    private void annotateOutcomeOnCurrentSpan(RagOutcome outcome) {
        try {
            Span span = Span.current();
            if (span != null && span.isRecording()) {
                SAFE_ATTRIBUTES.setAttribute(span, OUTCOME_ATTRIBUTE, outcome.name());
            }
        } catch (Exception ignored) {
            // Span 注解失败不影响业务回答
        }
    }
}
