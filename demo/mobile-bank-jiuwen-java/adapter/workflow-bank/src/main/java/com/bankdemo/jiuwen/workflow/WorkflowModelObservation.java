package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.NativeModelMeterObservation;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/** Projects actual Core model boundary values through the existing governed IO writer. */
final class WorkflowModelObservation {
    private static final String SOURCE_INSTANCE = UUID.randomUUID().toString();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ThreadLocal<PendingObservation> CURRENT = new ThreadLocal<>();
    static final String REASONING_REDACTION_VERSION = "jiuwen-reasoning-v1";
    static final String REASONING_IMPL_REF = sha256("jiuwen-model-reasoning-v1");
    private static final int MAX_REASONING_UTF8_BYTES = 3800;

    private record PendingObservation(String modelName, boolean observedByOwner, boolean streamingActive) { }

    static void request(Span span, Model model, Object messages) {
        request(span, model, messages, WorkflowLifecycleMeters::activeOrNoop);
    }

    static void request(Span span, Model model, Object messages, Supplier<WorkflowLifecycleMeters> lifecycleMeters) {
        String modelName = null;
        try {
            span.setAttribute("gen_ai.system", "openjiuwen");
            if (model != null && model.getModelConfig() != null && model.getModelConfig().getModelName() != null) {
                modelName = model.getModelConfig().getModelName();
                span.setAttribute("gen_ai.request.model", modelName);
                span.setAttribute("gen_ai.response.model", modelName);
            }
            WorkflowModelIo.write(span, "ai.io.prompt", WorkflowModelIo.ordinaryPayload(messages));
        } catch (RuntimeException ignored) { }
        boolean observedByOwner = (model instanceof NativeModelMeterObservation)
                || (model instanceof WorkflowModelFactory.ProviderStreamOptIn);
        var streamTarget = WorkflowFirstOutput.current();
        boolean streamingActive = (model instanceof WorkflowModelFactory.ProviderStreamOptIn)
                && streamTarget != null && streamTarget.model == model;
        CURRENT.set(new PendingObservation(modelName, observedByOwner, streamingActive));
        if (!observedByOwner) {
            resolveMeters(lifecycleMeters).recordLlmCallStarted(modelName);
        }
    }

    static void response(Span span, AssistantMessage response) {
        response(span, response, WorkflowLifecycleMeters::activeOrNoop);
    }

    static void response(Span span, AssistantMessage response, Supplier<WorkflowLifecycleMeters> lifecycleMeters) {
        PendingObservation pending = CURRENT.get();
        CURRENT.remove();
        if (response == null) {
            span.setAttribute("gen_ai.response.content.state", "NULL_MESSAGE");
            if (pending != null && !pending.streamingActive()) {
                resolveMeters(lifecycleMeters).recordLlmCallFailed(pending.modelName(), "empty_response");
            }
            return;
        }
        try {
            String content = response.getContentAsString();
            span.setAttribute("gen_ai.response.content.state", response.getContent() == null ? "ABSENT"
                    : content == null || content.isBlank() ? "BLANK" : "PRESENT");
            boolean noToolCalls = response.getToolCalls() == null || response.getToolCalls().isEmpty();
            if (noToolCalls && pending != null && !pending.streamingActive() && (content == null || content.isBlank())) {
                // Non-streaming NativeModelMeterObservation skips firstOutput, so inspect the returned message here.
                resolveMeters(lifecycleMeters).recordLlmCallFailed(pending.modelName(), "empty_response");
            }
            if (content != null) span.setAttribute("gen_ai.response.content.length", (long) content.length());
            String finish = response.getFinishReason();
            if (finish != null) span.setAttribute("gen_ai.response.finish_reason",
                    java.util.Set.of("stop", "length", "tool_calls", "content_filter", "error").contains(finish) ? finish : "OTHER");
            WorkflowModelIo.write(span, "ai.io.response", WorkflowModelIo.ordinaryPayload(response));
            emitReasoningEvent(span, extractReasoning(response));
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

    static void error(Model model, Throwable failure) {
        error(model, failure, WorkflowLifecycleMeters::activeOrNoop);
    }

    static void error(Model model, Throwable failure, Supplier<WorkflowLifecycleMeters> lifecycleMeters) {
        PendingObservation pending = CURRENT.get();
        CURRENT.remove();
        if (pending != null && pending.observedByOwner()) {
            return;
        }
        String modelName = pending != null && pending.modelName() != null ? pending.modelName()
                : (model != null && model.getModelConfig() != null ? model.getModelConfig().getModelName() : null);
        String errorType = failure == null ? "error" : failure.getClass().getSimpleName();
        resolveMeters(lifecycleMeters).recordLlmCallFailed(modelName, errorType);
    }

    private static WorkflowLifecycleMeters resolveMeters(Supplier<WorkflowLifecycleMeters> supplier) {
        WorkflowLifecycleMeters meters = supplier == null ? null : supplier.get();
        return meters == null ? WorkflowLifecycleMeters.NOOP : meters;
    }

    /** Extracts reasoning text from reasoningContent or fallback metadata fields without touching ordinary content. */
    private static String extractReasoning(AssistantMessage response) {
        if (response == null) return null;
        String direct = response.getReasoningContent();
        if (direct != null && !direct.isBlank()) return direct;
        var metadata = response.getMetadata();
        if (metadata != null) {
            for (String key : List.of("reasoning_content", "reasoningContent", "reasoning")) {
                if (metadata.get(key) instanceof String text && !text.isBlank()) {
                    return text;
                }
            }
        }
        return null;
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
        s = WorkflowModelIo.maskText(s);
        StringBuilder sb = new StringBuilder(s.length());
        int bytes = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            int charCount = Character.charCount(cp);
            boolean validChar = ((cp >= 0x20 && cp != 0x7F) || cp == '\n' || cp == '\t')
                    && !(cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE);
            if (validChar) {
                String ch = new String(Character.toChars(cp));
                int len = ch.getBytes(StandardCharsets.UTF_8).length;
                if (bytes + len > MAX_REASONING_UTF8_BYTES) break;
                sb.append(ch);
                bytes += len;
            }
            i += charCount;
        }
        String result = sb.toString().strip();
        while (result.startsWith("\uFEFF")) result = result.substring(1).strip();
        return result;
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
