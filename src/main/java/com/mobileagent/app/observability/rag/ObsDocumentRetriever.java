package com.mobileagent.app.observability.rag;

import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.rag.DocumentRetriever;
import com.mobileagent.app.rag.RagConstants;
import com.mobileagent.app.rag.RagDocument;
import com.mobileagent.app.observability.security.DataClassificationPolicy;
import com.mobileagent.app.observability.security.RedactingObservationHandler;
import com.mobileagent.app.observability.security.RedactionService;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.List;

/**
 * 检索埋点装饰器（沿用 {@code ObsChatModel} 装饰器模式）。
 *
 * <p>包裹任意 {@link DocumentRetriever} 实现，在「调 delegate → 记录指标 → 建/结 Span」三件套上
 * 完成 RAG 检索可观测，业务代码零改动。与 {@code ObsChatModel} 的差异（刻意简化）：
 * 检索为<b>同步</b>操作，无需流式 TTFT / held-span 复杂度，采用更简单的
 * 「创建 span → 执行 → finally 中 end span + record metrics」结构。
 *
 * <p>记录指标（经 {@link RagMetrics} → {@link com.mobileagent.app.observability.MetricsRegistry}）：
 * <ul>
 *   <li>{@code rag.retrieval.latency}  — 检索耗时</li>
 *   <li>{@code rag.retrieval.documents}— 返回文档数</li>
 * </ul>
 *
 * <p>命中率（{@code rag.retrieval.hit_rate}）<b>刻意不在此记录</b>（设计 v1.1 §5.3）：
 * 「最佳向量分 ≥ 阈值」只是候选层面的粗判，真正的命中还要看目录实体是否命中、精排结果如何。
 * 该样本由 {@code RagPipeline} 在精排后统一产生，每轮业务恰好一次。
 *
 * <p>I/O 走治理通道 {@code ai.io.prompt}/{@code ai.io.response}（与 LLM 同键），
 * 查询原文与召回文档写入详情页。Token 记本请求查询嵌入的估算输入量。
 */
@Slf4j
public class ObsDocumentRetriever implements DocumentRetriever {

    private static final RedactingObservationHandler SAFE_ATTRIBUTES =
            new RedactingObservationHandler(
                    new RedactionService(DataClassificationPolicy.bankDefaults()));

    private static volatile io.opentelemetry.api.trace.Tracer tracer =
            GlobalOpenTelemetry.getTracer(RagConstants.TRACER_NAME);

    public static void installTracer(io.opentelemetry.api.trace.Tracer installed) {
        if (installed != null) {
            tracer = installed;
        }
    }

    private final DocumentRetriever delegate;
    private final RagMetrics ragMetrics;
    private final String retrieverName;
    private final RagObservationLabels labels;
    private final String defaultAgentLayer;
    private final String defaultAgentName;

    /**
     * @param delegate          被装饰的原始检索器（如 MinimalReferenceRetriever）
     * @param ragMetrics        RAG 指标门面
     * @param retrieverName     检索器名，用于 metric tag 与 span 名（如 "simple"）
     * @param labels            受控标签取值（collection 与 vector_store），见 {@link RagObservationLabels}
     * @param defaultAgentLayer ThreadLocal 缺失时兜底层级（默认 "RAG"）
     * @param defaultAgentName  ThreadLocal 缺失时兜底名称（默认 retrieverName）
     */
    public ObsDocumentRetriever(DocumentRetriever delegate, RagMetrics ragMetrics,
                                String retrieverName, RagObservationLabels labels,
                                String defaultAgentLayer, String defaultAgentName) {
        this.delegate = delegate;
        this.ragMetrics = ragMetrics;
        this.retrieverName = retrieverName != null && !retrieverName.isBlank() ? retrieverName : "unknown";
        this.labels = labels != null ? labels : RagObservationLabels.referenceCorpus();
        this.defaultAgentLayer = defaultAgentLayer != null && !defaultAgentLayer.isBlank()
                ? defaultAgentLayer : RagConstants.DEFAULT_AGENT_LAYER;
        this.defaultAgentName = defaultAgentName != null && !defaultAgentName.isBlank()
                ? defaultAgentName : this.retrieverName;
    }

    @Override
    public List<RagDocument> retrieve(String query, int topK) {
        long start = System.nanoTime();
        ResolvedCtx rc = resolve();
        Span span = startBusinessSpan(rc, topK);
        writeQueryIo(span, query, topK);
        boolean ended = false;
        try {
            List<RagDocument> docs = delegate.retrieve(query, topK);
            // 纳秒精度直达指标层：本地/内存检索常在亚毫秒完成，
            // 先转整数毫秒会把 0.4ms 记成 0，让 RUN-006 在观测后端恒为 0（MET-003）。
            Duration latency = Duration.ofNanos(System.nanoTime() - start);

            int docCount = (docs != null) ? docs.size() : 0;

            if (span != null) {
                setSpanAttribute(span, "rag.doc.count", String.valueOf(docCount));
                RagSpanIo.writeResponse(span, RagSpanIo.docsResponse(docs));
            }

            // 只记"操作"（耗时 + 候选数）。命中判定归 RagPipeline，避免一次调用产生两个 hit 样本。
            // topK 在检索语义里就是"按多少 K 召回"，即 RUN-006 受控标签 top_k 的来源。
            ragMetrics.recordRetrieval(latency, topK, docCount, labels.storeName(),
                    RagConstants.TAG_COLLECTION, labels.collection(),
                    RagConstants.TAG_RETRIEVER, this.retrieverName);

            if (span != null) {
                span.setStatus(StatusCode.OK);
                span.end();
                ended = true;
            }
            return docs;
        } catch (Exception e) {
            if (span != null) {
                span.setStatus(StatusCode.ERROR);
                setSpanAttribute(span, "error.type", e.getClass().getSimpleName());
                RagSpanIo.writeResponse(span, RagSpanIo.errorResponse(e));
                span.end();
                ended = true;
            }
            ragMetrics.recordRetrievalError(this.retrieverName, e.getClass().getSimpleName());
            throw e;
        } finally {
            if (span != null && !ended) {
                span.end();
            }
        }
    }

    // ==================== OTel Span Helpers（同步，mirror ObsChatModel） ====================

    /**
     * 创建含业务属性的 OTel Span。层级来源优先级：
     *   1. AgentSpanContext (ThreadLocal) 显式 set 的层级 / 名称（真实 RAG 链路接入时）
     *   2. 构造时绑定的 defaultAgentLayer / defaultAgentName（缺失时兜底，确保 Span 带 agent.layer）
     * Tracer 不可用时返回 null（不影响主业务）。
     */
    private Span startBusinessSpan(ResolvedCtx rc, int topK) {
        try {
            io.opentelemetry.api.trace.Tracer otel = tracer;
            Span span = otel.spanBuilder(RagConstants.SPAN_RETRIEVE)
                    .setSpanKind(SpanKind.INTERNAL)
                    .startSpan();
            setSpanAttribute(span, "agent.layer", rc.layer);
            setSpanAttribute(span, "agent.name", rc.name);
            com.mobileagent.app.i18n.SpanDisplayNames.apply(
                    SAFE_ATTRIBUTES, span, "rag.retrieve", com.mobileagent.app.i18n.TurnContext.locale());
            setSpanAttribute(span, "intent", rc.intent);
            setSpanAttribute(span, "rag.collection", labels.collection());
            setSpanAttribute(span, "rag.index", labels.collection());
            setSpanAttribute(span, "rag.top_k", String.valueOf(topK));
            setSpanAttribute(span, "rag.retriever", this.retrieverName);
            return span;
        } catch (Exception e) {
            log.debug("[ObsDocumentRetriever] Failed to create business span: errorType={}",
                    e.getClass().getSimpleName());
            return null;
        }
    }

    /** 解析业务上下文：优先 AgentSpanContext (ThreadLocal)，缺失回退构造兜底 */
    private ResolvedCtx resolve() {
        ResolvedCtx rc = new ResolvedCtx();
        AgentSpanContext ctx = AgentSpanContext.get();
        if (ctx != null) {
            rc.layer = ctx.getAgentLayer();
            rc.name = ctx.getAgentName();
            rc.intent = ctx.getIntent();
        }
        if (rc.layer == null || rc.layer.isBlank()) rc.layer = defaultAgentLayer;
        if (rc.name == null || rc.name.isBlank()) rc.name = defaultAgentName;
        return rc;
    }

    private void writeQueryIo(Span span, String query, int topK) {
        if (span == null) {
            return;
        }
        RagSpanIo.writePrompt(span, RagSpanIo.retrievePrompt(
                query, labels.collection(), topK, this.retrieverName));
        int estimated = RagSpanIo.estimateQueryTokens(query);
        if (estimated > 0) {
            setSpanAttribute(span, "ai.token.input", String.valueOf(estimated));
            setSpanAttribute(span, "ai.token.output", "0");
        }
    }

    private void setSpanAttribute(Span span, String key, String value) {
        try {
            SAFE_ATTRIBUTES.setAttribute(span, key, value);
        } catch (Exception e) {
            log.debug("[ObsDocumentRetriever] Failed to set span attribute: key={}, errorType={}",
                    key, e.getClass().getSimpleName());
        }
    }

    /** 解析后的业务上下文（层级 / 名称 / intent） */
    private static final class ResolvedCtx {
        String layer;
        String name;
        String intent;
    }
}
