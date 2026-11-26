package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.tracer.*;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.extensions.tracerotel.OtelTracerConfig;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.OtelJsonAgentHandler;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.OtelRailBinding;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.Span;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** Routes native events to request-local instances of the existing handler. No new LLM/Tool spans. */
final class WorkflowAgentTelemetry extends TraceExtAgentHandler implements AutoCloseable {
    private static final String NAME = "workflow_bank_native_agent";
    static final boolean PERSIST_RAW = Boolean.parseBoolean(System.getenv("OBS_DEMO_REASONING_PERSIST_RAW"));
    private static final String SOURCE_INSTANCE = java.util.UUID.randomUUID().toString();
    private record RequestBinding(OtelJsonAgentHandler handler, WorkflowRequestContext request,
                                  Map<String, Span> models) { }
    private final Map<String,RequestBinding> requests = new ConcurrentHashMap<>();
    private final Tracer tracer;

    WorkflowAgentTelemetry(Tracer tracer) {
        this.tracer = tracer;
        synchronized (TracerHandlerRegistry.class) {
            if (!TracerHandlerRegistry.getAgentHandlers().isEmpty() || !TracerHandlerRegistry.getWorkflowHandlers().isEmpty()) {
                throw new IllegalStateException("WORKFLOW_OTEL_OWNER_CONFLICT");
            }
            TracerHandlerRegistry.registerHandler(NAME, this);
        }
    }

    /** Core calls this globally during session construction. Never keep a last-session identity. */
    @Override public void setTraceId(String ignored) { }

    AutoCloseable bind(ReActAgent agent, AgentSession session, WorkflowRequestContext request) {
        String nativeId = session.getInner().tracer().getTracerAgentSpanManager().getTraceId();
        var handler = new OtelJsonAgentHandler(tracer, OtelTracerConfig.builder().isRedactionEnabled(true)
                .shouldRedactPrompts(false).shouldRedactCompletions(false)
                .maxAttrLength(32768).build());
        handler.setTraceId(nativeId);
        var scoped = new RequestBinding(handler, request, new ConcurrentHashMap<>());
        if (requests.putIfAbsent(nativeId, scoped) != null) throw new IllegalStateException("NATIVE_REQUEST_ALREADY_BOUND");
        try {
            var binding = OtelRailBinding.bind(agent, request.sessionId(),
                    io.opentelemetry.api.trace.Span.fromContext(request.observationContext()), request.inputTurnId());
            if (!binding.isEnabled()) throw new IllegalStateException("NATIVE_REQUEST_BINDING_UNAVAILABLE");
            return () -> { try { binding.close(); } finally { requests.remove(nativeId, scoped); } };
        } catch (RuntimeException failure) { requests.remove(nativeId, scoped); throw failure; }
    }

    private void dispatch(TraceAgentSpan span, Consumer<OtelJsonAgentHandler> event) {
        var binding = span == null ? null : requests.get(span.getTraceId());
        if (binding != null) event.accept(binding.handler());
    }
    private void start(TraceAgentSpan span, Consumer<OtelJsonAgentHandler> event) {
        var binding = span == null ? null : requests.get(span.getTraceId());
        if (binding == null) return;
        event.accept(binding.handler());
        var current = io.opentelemetry.api.trace.Span.current();
        var parent = io.opentelemetry.api.trace.Span.fromContext(binding.request().observationContext()).getSpanContext();
        if (parent.isValid() && current.getSpanContext().isValid() && current.getSpanContext().getTraceId().equals(parent.getTraceId())) {
            current.setAttribute("session.id", binding.request().sessionId());
            current.setAttribute("input.turn.id", binding.request().inputTurnId());
            current.setAttribute("system.key", binding.request().systemKey());
            current.setAttribute("producer", binding.request().producer());
        }
    }
    public void onLlmStart(TraceAgentSpan s,Object i,Map<String,Object> m) {
        Span before = Span.current();
        Object ordinaryInput = WorkflowModelIo.ordinaryPayload(i);
        start(s,h -> h.onLlmStart(s,ordinaryInput,m));
        var binding = s == null ? null : requests.get(s.getTraceId());
        Span current = Span.current();
        if (binding != null && current.isRecording()
                && !before.getSpanContext().equals(current.getSpanContext())
                && current.getSpanContext().getTraceId().equals(
                        Span.fromContext(binding.request().observationContext()).getSpanContext().getTraceId())) {
            binding.models().put(s.getInvokeId(), current);
            WorkflowModelIo.write(current, "ai.io.prompt", ordinaryInput);
        }
    }
    public void onLlmRequest(TraceAgentSpan s,Map<String,Object> m) { dispatch(s,h -> h.onLlmRequest(s,m)); }
    public void onLlmEnd(TraceAgentSpan s,Object o) {
        var binding = s == null ? null : requests.get(s.getTraceId());
        if (binding == null) return;
        Span model = binding.models().remove(s.getInvokeId());
        try {
            if (PERSIST_RAW && model != null) emitRecommendationReasoning(model, binding.request(),
                    o instanceof Map<?, ?> outputs ? outputs.get("outputs") : o);
        } catch (RuntimeException ignored) {
            // Observation failure must not interrupt SDK completion.
        } finally {
            Object ordinaryOutput = WorkflowModelIo.ordinaryPayload(o);
            if (model != null) WorkflowModelIo.write(model, "ai.io.response", ordinaryOutput);
            binding.handler().onLlmEnd(s, ordinaryOutput);
        }
    }
    public void onLlmError(TraceAgentSpan s,Throwable e) {
        var binding = s == null ? null : requests.get(s.getTraceId());
        if (binding != null) {
            binding.models().remove(s.getInvokeId());
            binding.handler().onLlmError(s,e);
        }
    }

    private static void emitRecommendationReasoning(Span span, WorkflowRequestContext request, Object response) {
        if (!(response instanceof AssistantMessage message) || message.getToolCalls() == null
                || message.getToolCalls().stream().noneMatch(tool -> tool != null
                        && "run_wealth_workflow".equals(tool.getName()))) return;
        String raw = message.getReasoningContent();
        if (raw == null || raw.isBlank() || utf8(raw).length > 4 * 1024) return;
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        String invocation = span.getSpanContext().getTraceId() + span.getSpanContext().getSpanId();
        String id = sha(mapper.createArrayNode().add(request.producer()).add(SOURCE_INSTANCE)
                .add(invocation).add("JIUWEN_MODEL").add("1").toString());
        var record = mapper.createObjectNode().put("schema_version", "1").put("record_id", id)
                .put("source_instance_id", SOURCE_INSTANCE).put("source_channel", "JIUWEN_MODEL")
                .put("source_kind", "MODEL_STAGE").put("record_kind", "REASONING_OBSERVED")
                .put("model_role", "wealth-recommend").put("invocation_id", invocation)
                .put("source_sequence", "1").put("summary_code", "INDEPENDENT_REASONING_OBSERVED");
        var data = record.putObject("data");
        data.putObject("observed_fragments").put("type", "INTEGER").put("value", "1");
        data.putObject("raw_text").put("type", "TEXT").put("value", raw);
        data.putObject("raw_sha256").put("type", "TEXT").put("value", sha(raw));
        String payload = record.toString();
        if (utf8(payload).length <= 16 * 1024) {
            span.addEvent("obs.process.record.v1", io.opentelemetry.api.common.Attributes.builder()
                    .put("obs.process.payload", payload).build());
        }
    }

    private static byte[] utf8(String text) {
        return text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static String sha(String text) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(utf8(text)));
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
    public void onPluginStart(TraceAgentSpan s,Object i,Map<String,Object> m) { start(s,h -> h.onPluginStart(s,i,m)); }
    public void onPluginEnd(TraceAgentSpan s,Object o) { dispatch(s,h -> h.onPluginEnd(s,o)); }
    public void onPluginError(TraceAgentSpan s,Throwable e) { dispatch(s,h -> h.onPluginError(s,e)); }
    public void onPromptStart(TraceAgentSpan s,Object i,Map<String,Object> m) { start(s,h -> h.onPromptStart(s,i,m)); }
    public void onPromptEnd(TraceAgentSpan s,Object o) { dispatch(s,h -> h.onPromptEnd(s,o)); }
    public void onPromptError(TraceAgentSpan s,Throwable e) { dispatch(s,h -> h.onPromptError(s,e)); }
    public void onChainStart(TraceAgentSpan s,Object i,Map<String,Object> m) { start(s,h -> h.onChainStart(s,i,m)); }
    public void onChainEnd(TraceAgentSpan s,Object o) { dispatch(s,h -> h.onChainEnd(s,o)); }
    public void onChainError(TraceAgentSpan s,Throwable e) { dispatch(s,h -> h.onChainError(s,e)); }
    public void onRetrieverStart(TraceAgentSpan s,Object i,Map<String,Object> m) { start(s,h -> h.onRetrieverStart(s,i,m)); }
    public void onRetrieverEnd(TraceAgentSpan s,Object o) { dispatch(s,h -> h.onRetrieverEnd(s,o)); }
    public void onRetrieverError(TraceAgentSpan s,Throwable e) { dispatch(s,h -> h.onRetrieverError(s,e)); }
    public void onEvaluatorStart(TraceAgentSpan s,Object i,Map<String,Object> m) { start(s,h -> h.onEvaluatorStart(s,i,m)); }
    public void onEvaluatorEnd(TraceAgentSpan s,Object o) { dispatch(s,h -> h.onEvaluatorEnd(s,o)); }
    public void onEvaluatorError(TraceAgentSpan s,Throwable e) { dispatch(s,h -> h.onEvaluatorError(s,e)); }
    // Workflow graph ownership remains with the real node wrapper, not the native Agent handler.
    public void onWorkflowStart(TraceAgentSpan s,Object i,Map<String,Object> m) { }
    public void onWorkflowEnd(TraceAgentSpan s,Object o) { }
    public void onWorkflowError(TraceAgentSpan s,Throwable e) { }

    public void close() {
        if (!requests.isEmpty()) throw new IllegalStateException("NATIVE_REQUESTS_STILL_ACTIVE");
        synchronized (TracerHandlerRegistry.class) {
            if (TracerHandlerRegistry.getAgentHandlers().get(NAME) == this) TracerHandlerRegistry.unregisterHandler(NAME);
        }
    }
}
