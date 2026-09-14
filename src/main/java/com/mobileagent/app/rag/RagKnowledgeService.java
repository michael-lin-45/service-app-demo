package com.mobileagent.app.rag;

/**
 * 业务知识检索门面（测试方案 §5 冻结接口，设计 v1.1 §6.1）。
 *
 * <p>业务方（{@code WealthInterpretGraphConfig}）只依赖本接口，零感知检索/精排/指标细节：
 * <pre>
 *   resolve product -&gt; retrieve/rerank -&gt; classify outcome -&gt; build evidence prompt
 * </pre>
 * 调用点固定在"创建流式 LLM 请求之前"，因此检索 Span 天然成为当前 Graph 节点 Span 的子级，
 * 且原始知识正文不会进入 Graph State / Checkpoint / Session Replay。
 *
 * <p><b>契约</b>：
 * <ul>
 *   <li>依赖故障（Embedding / 索引 / Provider）<b>不抛异常</b>：返回
 *       {@code retrievalOutcome=ERROR} 并按降级矩阵给出业务结果，由调用方决定回答形态；
 *   <li>每次调用恰好产生一个 hit-rate 样本（由 {@link RagPipeline} 保证），
 *       成功、空结果、异常都在分母内；
 *   <li>不返回任何高基数字段（账户号、客户名、traceId），结果只带受控诊断键。
 * </ul>
 */
@FunctionalInterface
public interface RagKnowledgeService {

    /**
     * 检索目标产品的知识依据。
     *
     * @param productName   从用户话语中解析出的产品名（可为 {@code null}，此时按用户问题检索）
     * @param userQuestion  用户本轮原话，用于构造受限查询
     * @return 业务结果；永不为 {@code null}
     */
    RagKnowledgeResult retrieve(String productName, String userQuestion);
}
