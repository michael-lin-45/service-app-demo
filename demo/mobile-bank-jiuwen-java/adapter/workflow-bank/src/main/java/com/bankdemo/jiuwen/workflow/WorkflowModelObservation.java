package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;

/** Projects actual Core model boundary values through the existing governed IO writer. */
final class WorkflowModelObservation {
    private static final String SOURCE_INSTANCE = UUID.randomUUID().toString();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final String REASONING_REDACTION_VERSION = "jiuwen-reasoning-v1";
    static final String REASONING_IMPL_REF = sha256("jiuwen-model-reasoning-v1");
    private static final int MAX_REASONING_UTF8_BYTES = 3800;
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
            if (WorkflowAgentTelemetry.PERSIST_RAW) {
                emitReasoningEvent(span, response.getReasoningContent());
            }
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

    /** Unified L0/L1/L2 reasoning capture: emits governed obs.process.record.v1 when thinking returns reasoningContent. */
    private static void emitReasoningEvent(Span span, String rawReasoning) {
        if (span == null || !span.isRecording() || rawReasoning == null || rawReasoning.isBlank()) return;
        String cleaned = sanitizeReasoning(rawReasoning);
        if (cleaned.isBlank()) return;
        try {
            var ctx = span.getSpanContext();
            if (ctx == null || !ctx.isValid()) return;
            String invocation = ctx.getTraceId() + ctx.getSpanId();
            String id = sha256(MAPPER.createArrayNode()
                    .add(WorkflowBankApplication.PRODUCER)
                    .add(SOURCE_INSTANCE)
                    .add(invocation)
                    .add("JIUWEN_MODEL")
                    .add("1")
                    .toString());
            var record = MAPPER.createObjectNode()
                    .put("schema_version", "1")
                    .put("record_id", id)
                    .put("source_instance_id", SOURCE_INSTANCE)
                    .put("source_channel", "JIUWEN_MODEL")
                    .put("source_kind", "MODEL_STAGE")
                    .put("record_kind", "REASONING_OBSERVED")
                    .put("invocation_id", invocation)
                    .put("source_sequence", "1")
                    .put("summary_code", "INDEPENDENT_REASONING_OBSERVED")
                    .put("implementation_ref", REASONING_IMPL_REF);
            var data = record.putObject("data");
            data.putObject("observed_fragments").put("type", "INTEGER").put("value", "1");
            data.putObject("content_state").put("type", "TEXT").put("value", "READABLE_SUMMARY");
            data.putObject("content_source").put("type", "TEXT").put("value", "VENDOR_SUMMARY");
            data.putObject("content_text").put("type", "TEXT").put("value", cleaned);
            data.putObject("content_sha256").put("type", "TEXT").put("value", sha256(cleaned));
            data.putObject("content_redaction_version").put("type", "TEXT").put("value", REASONING_REDACTION_VERSION);
            String payload = record.toString();
            if (payload.getBytes(StandardCharsets.UTF_8).length <= 8 * 1024) {
                span.addEvent("obs.process.record.v1", Attributes.builder()
                        .put("obs.process.payload", payload).build());
            }
        } catch (RuntimeException ignored) { }
    }

    private static String sanitizeReasoning(String raw) {
        String s = raw.replace("\r\n", "\n").replace("\r", "\n");
        if (s.startsWith("\uFEFF")) s = s.substring(1);
        StringBuilder sb = new StringBuilder(s.length());
        int bytes = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            int charCount = Character.charCount(cp);
            if ((cp >= 0x20 && cp != 0x7F) || cp == '\n' || cp == '\t') {
                String ch = new String(Character.toChars(cp));
                int len = ch.getBytes(StandardCharsets.UTF_8).length;
                if (bytes + len > MAX_REASONING_UTF8_BYTES) break;
                sb.append(ch);
                bytes += len;
            }
            i += charCount;
        }
        return sb.toString().strip();
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
