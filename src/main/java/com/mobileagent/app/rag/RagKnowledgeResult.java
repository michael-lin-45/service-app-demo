package com.mobileagent.app.rag;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 业务层 RAG 结果（测试方案 §5 冻结接口，设计 v1.1 §6.3）。
 *
 * <p><b>与 {@link RagRetrieveResult} 的区别</b>：后者是"检索链路"的结果（原始候选、精排序、
 * 唯一命中判定），本类是"业务可用性"的结果 —— 它在检索判定之上再迭加一层
 * 「产品目录能不能兜底」的判断：
 * <ul>
 *   <li>{@link #retrievalOutcome} —— 只可能是 {@code HIT|EMPTY|ERROR}，是 QLT-011 的来源，
 *       <b>业务层不得改写它</b>（把 ERROR 美化成 EMPTY 会让故障从指标里消失）；
 *   <li>{@link #businessOutcome} —— 允许为 {@link RagOutcome#FALLBACK_HIT}：
 *       检索没拿到向量证据，但目录实体命中，于是只用结构化事实作答；
 *   <li>{@link #retrievalOutcome} 为 {@code null} 表示<b>没有进入 RAG</b>
 *       （{@code rag.enabled=false}），此时业务仍可回退到目录事实，但不会产生任何 RAG 查询指标。
 * </ul>
 *
 * <p><b>依据的唯一入口是 {@link #evidenceText()}</b>：Prompt 层不允许自己去翻
 * {@code documents} 或再查一次目录，否则"给模型看的依据"与"被判定为命中的依据"会各说一套。
 *
 * <p>{@link #documents} 是<b>业务视图</b>而非检索原始顺序：目标产品的文档被固定提到首位
 * （见 {@code ProductCatalogRagKnowledgeService}），因为把向量分更高的其他产品放在首位
 * 会让收益/费率被张冠李戴。其余候选保留在后面，供诊断与后续多产品对比扩展使用。
 */
public record RagKnowledgeResult(
        RagOutcome retrievalOutcome,
        RagOutcome businessOutcome,
        List<RagDocument> documents,
        int candidateCount,
        String knowledgeVersion,
        String fallbackEvidence,
        Map<String, Object> diagnostics) {

    public RagKnowledgeResult {
        documents = (documents == null)
                ? List.of() : Collections.unmodifiableList(new ArrayList<>(documents));
        diagnostics = (diagnostics == null)
                ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(diagnostics));
    }

    /** 业务是否拿到了可以进 Prompt 的产品事实。 */
    public boolean hasEvidence() {
        return businessOutcome == RagOutcome.HIT || businessOutcome == RagOutcome.FALLBACK_HIT;
    }

    /**
     * 进入 Prompt 的唯一依据正文。
     *
     * <p>优先级：目录结构化回退依据 → 首位文档正文。无依据时返回空串
     * （调用方据此走受控无资料回答，而不是拿空事实去问模型）。
     *
     * @return 依据正文；永不为 {@code null}
     */
    public String evidenceText() {
        if (!hasEvidence()) {
            return "";
        }
        if (fallbackEvidence != null && !fallbackEvidence.isBlank()) {
            return fallbackEvidence.trim();
        }
        if (documents.isEmpty()) {
            return "";
        }
        RagDocument first = documents.get(0);
        if (first == null || first.getContent() == null) {
            return "";
        }
        return first.getContent().trim();
    }
}
