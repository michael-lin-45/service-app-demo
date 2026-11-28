package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import io.opentelemetry.api.trace.Span;

/** Projects actual Core model boundary values through the existing governed IO writer. */
final class WorkflowModelObservation {
    static void request(Span span, Model model, Object messages) {
        try {
            span.setAttribute("gen_ai.system", "openjiuwen");
            if (model.getModelConfig() != null && model.getModelConfig().getModelName() != null) {
                String modelName = model.getModelConfig().getModelName();
                span.setAttribute("gen_ai.request.model", modelName);
                span.setAttribute("gen_ai.response.model", modelName);
            }
            WorkflowModelIo.write(span, "ai.io.prompt", WorkflowModelIo.ordinaryPayload(messages));
        } catch (RuntimeException ignored) { }
    }
    static void response(Span span, AssistantMessage response) {
        if (response == null) {
            span.setAttribute("gen_ai.response.content.state", "NULL_MESSAGE");
            return;
        }
        try {
            String content = response.getContentAsString();
            span.setAttribute("gen_ai.response.content.state", response.getContent() == null ? "ABSENT"
                    : content == null || content.isBlank() ? "BLANK" : "PRESENT");
            if (content != null) span.setAttribute("gen_ai.response.content.length", (long) content.length());
            String finish = response.getFinishReason();
            if (finish != null) span.setAttribute("gen_ai.response.finish_reason",
                    java.util.Set.of("stop", "length", "tool_calls", "content_filter", "error").contains(finish) ? finish : "OTHER");
            WorkflowModelIo.write(span, "ai.io.response", WorkflowModelIo.ordinaryPayload(response));
            var metadata = response.getUsageMetadata();
            var usage = metadata == null ? null : metadata.getProviderTokenUsage();
            if (usage == null) return;
            if ("PRESENT".equals(usage.inputState()) && usage.inputTokens() != null && usage.inputTokens() >= 0) {
                span.setAttribute("gen_ai.usage.input_tokens", usage.inputTokens());
            }
            if ("PRESENT".equals(usage.outputState()) && usage.outputTokens() != null && usage.outputTokens() >= 0) {
                span.setAttribute("gen_ai.usage.output_tokens", usage.outputTokens());
            }
        } catch (RuntimeException ignored) { }
    }
}
