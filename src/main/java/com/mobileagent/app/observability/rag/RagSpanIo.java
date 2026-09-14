package com.mobileagent.app.observability.rag;

import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.rag.MatchType;
import com.mobileagent.app.rag.RagConstants;
import com.mobileagent.app.rag.RagDocument;
import io.opentelemetry.api.trace.Span;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * RAG span 的治理 I/O 文本（与 {@code ObsChatModel} 的 {@code ai.io.*} 同通道）。
 *
 * <p>格式按行可解析，供 Trace 详情把检索/精排画成 QUERY 卡 + 文档卡：
 * <pre>
 *   [QUERY] 用户查询
 *   index: demo-product-catalog-v1
 *   top_k: 8
 *
 *   [DOC 1] score=0.9100 match=EXACT_NAME id=product:P0001234 name=稳利宝
 *   文档正文
 * </pre>
 */
final class RagSpanIo {

    /** 与 {@code ObsChatModel} 估算口径一致：中英混合约 1.5 字符 / token。 */
    static final double CHARS_PER_TOKEN = 1.5;

    private RagSpanIo() {
    }

    static void writePrompt(Span span, String text) {
        writeGoverned(span, "ai.io.prompt", text);
    }

    static void writeResponse(Span span, String text) {
        writeGoverned(span, "ai.io.response", text);
    }

    /** RAG 排查需要原文 I/O，不跟 LLM 的 include-prompt 开关走。 */
    private static void writeGoverned(Span span, String key, String text) {
        if (span == null) {
            return;
        }
        try {
            span.setAttribute(key, AgentSpanContext.clipGovernedContent(text));
        } catch (Exception ignored) {
            // 不影响检索主路径
        }
    }

    static String retrievePrompt(String query, String index, int topK, String retriever) {
        StringBuilder sb = new StringBuilder();
        appendQuery(sb, query);
        appendMeta(sb, "index", index);
        appendMeta(sb, "top_k", String.valueOf(topK));
        appendMeta(sb, "retriever", retriever);
        return sb.toString();
    }

    static String rerankPrompt(String query, List<RagDocument> candidates, int topK, String reranker) {
        StringBuilder sb = new StringBuilder();
        appendQuery(sb, query);
        appendMeta(sb, "candidates", String.valueOf(candidates == null ? 0 : candidates.size()));
        appendMeta(sb, "top_k", String.valueOf(topK));
        appendMeta(sb, "reranker", reranker);
        sb.append('\n');
        appendDocs(sb, candidates);
        return sb.toString();
    }

    static String docsResponse(List<RagDocument> docs) {
        if (docs == null || docs.isEmpty()) {
            return "[EMPTY] 未召回文档";
        }
        StringBuilder sb = new StringBuilder();
        appendDocs(sb, docs);
        return sb.toString();
    }

    static String errorResponse(Throwable error) {
        String type = (error == null || error.getClass() == null)
                ? "Error"
                : error.getClass().getSimpleName();
        return "[ERROR] " + type;
    }

    /** 查询向量化的输入 token 估算（本请求嵌入查询；索引构建不计入本 span）。 */
    static int estimateQueryTokens(String query) {
        int n = query == null ? 0 : query.length();
        if (n <= 0) {
            return 0;
        }
        return Math.max(1, (int) Math.ceil(n / CHARS_PER_TOKEN));
    }

    private static void appendQuery(StringBuilder sb, String query) {
        sb.append("[QUERY] ").append(clipQuery(query)).append('\n');
    }

    private static void appendMeta(StringBuilder sb, String key, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        sb.append(key).append(": ").append(value.trim()).append('\n');
    }

    private static void appendDocs(StringBuilder sb, List<RagDocument> docs) {
        if (docs == null || docs.isEmpty()) {
            return;
        }
        for (int i = 0; i < docs.size(); i++) {
            RagDocument doc = docs.get(i);
            if (i > 0) {
                sb.append('\n');
            }
            sb.append("[DOC ").append(i + 1).append(']');
            if (doc == null) {
                sb.append(" (null)\n");
                continue;
            }
            sb.append(" score=").append(String.format(Locale.ROOT, "%.4f", doc.getScore()));
            Map<String, Object> meta = doc.getMetadata();
            String match = str(meta, MatchType.METADATA_KEY);
            if (!match.isEmpty()) {
                sb.append(" match=").append(match);
            }
            if (doc.getId() != null && !doc.getId().isBlank()) {
                sb.append(" id=").append(doc.getId().trim());
            }
            String name = firstMeta(meta, "product_name", "title", "name");
            if (!name.isEmpty()) {
                sb.append(" name=").append(name);
            }
            sb.append('\n');
            String body = doc.getContent() == null ? "" : doc.getContent();
            if (!body.isBlank()) {
                sb.append(body.strip()).append('\n');
            }
        }
    }

    private static String clipQuery(String query) {
        String text = query == null ? "" : query;
        if (text.length() <= RagConstants.SPAN_QUERY_MAX_LENGTH) {
            return text;
        }
        return text.substring(0, RagConstants.SPAN_QUERY_MAX_LENGTH) + "…[truncated]";
    }

    private static String firstMeta(Map<String, Object> meta, String... keys) {
        if (meta == null) {
            return "";
        }
        for (String key : keys) {
            String value = str(meta, key);
            if (!value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    private static String str(Map<String, Object> meta, String key) {
        if (meta == null || key == null) {
            return "";
        }
        Object raw = meta.get(key);
        return raw == null ? "" : String.valueOf(raw).trim();
    }
}
