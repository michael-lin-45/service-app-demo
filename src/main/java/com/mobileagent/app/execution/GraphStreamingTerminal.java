package com.mobileagent.app.execution;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.data.StreamChunk;

import java.util.List;
import java.util.Map;

/**
 * Streaming-path terminal: keep the same business fields as {@code checkGraphResult}.
 * COMPLETE may carry {@code _outputContent} for WorkflowOutput / L2 bridging;
 * SSE user text still comes from CHUNK when the node also emitted {@code streaming_output}.
 */
final class GraphStreamingTerminal {

    private GraphStreamingTerminal() {
    }

    static StreamChunk fromState(OverAllState state, String intent) {
        String content = text(state, "_outputContent");
        String summary = text(state, "_summaryContent");
        String businessType = text(state, "_businessType");
        String businessResultCode = text(state, "_businessResultCode");
        StreamChunk chunk = StreamChunk.builder()
                .type(com.mobileagent.app.data.ChunkType.COMPLETE)
                .intent(intent)
                .content(content != null && !content.isBlank() ? content : null)
                .summary(summary != null && !summary.isBlank() ? summary : null)
                .cards(cards(state))
                .knowledgeEvidence(knowledge(state, intent))
                .build();
        if (businessType != null && !businessType.isBlank()
                && businessResultCode != null && !businessResultCode.isBlank()) {
            return chunk.withBusinessResult(businessType, businessResultCode);
        }
        return chunk;
    }

    static List<Map<String, Object>> cards(OverAllState state) {
        return state == null ? List.of() : state.<List<Map<String, Object>>>value("__readonlyCards").orElse(List.of());
    }

    static java.util.Map<String, Object> knowledge(OverAllState state, String intent) {
        if (state == null || !"WEALTH_INTERPRET".equals(intent)) return null;
        Object value = state.value("_knowledgeEvidence").orElse(null);
        return value instanceof java.util.Map<?, ?> map ? com.mobilebank.contract.KnowledgeEvidence.project(map) : null;
    }

    private static String text(OverAllState state, String key) {
        if (state == null) {
            return null;
        }
        Object value = state.value(key).orElse(null);
        return value == null ? null : value.toString();
    }
}
