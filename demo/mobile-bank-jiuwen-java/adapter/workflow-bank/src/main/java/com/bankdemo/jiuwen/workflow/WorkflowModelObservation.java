package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.NativeModelMeterObservation;
import com.bankdemo.jiuwen.result.meter.TrustedExecution;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobilebank.cohort.NativeTurnRoster;
import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.exception.StatusCode;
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
    private static final boolean REASONING_CAPTURE_ENABLED = Boolean.parseBoolean(
            System.getenv().getOrDefault("OBS_REASONING_CAPTURE_ENABLED", "true"));

    private record PendingObservation(String modelName, boolean observedByOwner, boolean streamingActive,
                                      Runnable markContextLimit) { }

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
        CURRENT.set(new PendingObservation(modelName, observedByOwner, streamingActive, beginInference()));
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
            observeReasoning(span, response, WorkflowBankApplication.PRODUCER, null);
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
        if (pending != null && contextLimit(failure)) pending.markContextLimit().run();
        if (pending != null && pending.observedByOwner()) {
            return;
        }
        String modelName = pending != null && pending.modelName() != null ? pending.modelName()
                : (model != null && model.getModelConfig() != null ? model.getModelConfig().getModelName() : null);
        String errorType = failure == null ? "error" : failure.getClass().getSimpleName();
        resolveMeters(lifecycleMeters).recordLlmCallFailed(modelName, errorType);
    }

    static Runnable beginInference() {
        var request = TrustedExecution.currentP05Request();
        return NativeTurnRoster.modelEntered(request == null ? null : request.requestId());
    }

    static boolean contextLimit(Throwable failure) {
        for (int depth = 0; failure != null && depth < 12; depth++, failure = failure.getCause()) {
            if (failure instanceof BaseError error && error.getStatus() == StatusCode.MODEL_CONTEXT_LENGTH_EXCEEDED) {
                return true;
            }
        }
        return false;
    }

    private static WorkflowLifecycleMeters resolveMeters(Supplier<WorkflowLifecycleMeters> supplier) {
        WorkflowLifecycleMeters meters = supplier == null ? null : supplier.get();
        return meters == null ? WorkflowLifecycleMeters.NOOP : meters;
    }

    private static boolean hasReasoning(AssistantMessage response) {
        String direct = response.getReasoningContent();
        if (direct != null && !direct.isBlank()) return true;
        var metadata = response.getMetadata();
        if (metadata != null) {
            for (String key : List.of("reasoning_content", "reasoningContent", "reasoning")) {
                if (metadata.get(key) instanceof String text && !text.isBlank()) return true;
            }
        }
        return false;
    }

    /** Records presence at the model boundary. The SDK reasoning fields contain no approved public summary. */
    static void observeReasoning(Span span, AssistantMessage response, String producer, String role) {
        if (!REASONING_CAPTURE_ENABLED || span == null || !span.isRecording() || response == null) return;
        try {
            if (!hasReasoning(response)) return;
            var ctx = span.getSpanContext();
            if (ctx == null || !ctx.isValid()) return;
            String invocation = ctx.getTraceId() + ctx.getSpanId();
            String id = sha256(MAPPER.createArrayNode()
                    .add(producer)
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
                    .put("summary_code", "INDEPENDENT_REASONING_OBSERVED");
            if (role != null) record.put("model_role", role);
            var data = record.putObject("data");
            data.putObject("observed_fragments").put("type", "INTEGER").put("value", "1");
            data.putObject("content_state").put("type", "TEXT").put("value", "METADATA_ONLY");
            span.addEvent("obs.process.record.v1", Attributes.builder()
                    .put("obs.process.payload", record.toString()).build());
        } catch (RuntimeException ignored) { }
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
