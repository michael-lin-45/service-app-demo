package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.trace.Span;
import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/** Real Workflow LocalFunction body witness. Does not manufacture SDK Agent/kernel identities. */
final class WorkflowToolBodyObservation {
    static final String SOURCE = "BANK_WORKFLOW_TOOL_BODY_V1";
    private static final Set<String> TOOLS = Set.of("execute_transfer", "recommend_wealth");
    record Event(String bodyId, String phase, String toolName, WorkflowToolExecutionContext.Frame execution,
                 String traceId, String spanId, long monotonicNanos, String errorCategory) { }
    private final LongCounter counter;
    private final BooleanSupplier recording;
    private final List<Event> events = new ArrayList<>();
    private final AtomicLong lost = new AtomicLong();
    WorkflowToolBodyObservation(LongCounter counter, BooleanSupplier recording) {
        this.counter = counter; this.recording = Objects.requireNonNull(recording);
    }
    synchronized List<Event> events() { return List.copyOf(events); }
    long lostObservations() { return lost.get(); }
    private synchronized void append(Event event) {
        if (events.size() < 2048) events.add(event); else lost.incrementAndGet();
    }
    Tool wrap(Tool tool) {
        if (!(tool instanceof LocalFunction original) || tool instanceof ObservedFunction
                || !TOOLS.contains(tool.getCard().getName())) return tool;
        return new ObservedFunction(original);
    }
    private final class ObservedFunction extends LocalFunction {
        ObservedFunction(LocalFunction original) {
            super(original.getCard(), (inputs, kwargs) -> {
                // First statement inside the actual, schema-validated function body.
                var body = begin(original.getCard().getName());
                try {
                    Object result = original.getContextFunc() != null
                            ? original.getContextFunc().apply(inputs, kwargs) : original.getFunc().apply(inputs);
                    if (result instanceof CompletionStage<?> pending) {
                        return pending.whenComplete((value, failure) -> body.finish(failure));
                    }
                    body.finish(null);
                    return result;
                } catch (RuntimeException | Error failure) {
                    body.finish(failure);
                    throw failure;
                }
            });
        }
    }
    private Body begin(String name) {
        var body = new Body(name, WorkflowToolExecutionContext.current(), WorkflowToolExecutionContext.writableSpan());
        body.event("ENTER", null);
        return body;
    }
    private final class Body {
        private final String id = "wfbody-" + UUID.randomUUID();
        private final String name;
        private final WorkflowToolExecutionContext.Frame execution;
        private final Span span;
        private final AtomicBoolean finished = new AtomicBoolean();
        Body(String name, WorkflowToolExecutionContext.Frame execution, Span span) {
            this.name = name; this.execution = execution; this.span = span;
        }
        void event(String phase, String category) {
            try {
                var sc = span.getSpanContext();
                append(new Event(id, phase, name, execution, sc.isValid() ? sc.getTraceId() : null,
                        sc.isValid() ? sc.getSpanId() : null, System.nanoTime(), category));
                var attributes = Attributes.builder().put("bank.observation.source", SOURCE)
                        .put("bank.tool.body.id", id).put("tool.name", name).put("bank.tool.body.phase", phase);
                if (execution != null) attributes.put("graph.run.id", execution.scope().runId())
                        .put("graph.node.execution.id", execution.nodeExecutionId());
                span.addEvent("bank.workflow.tool.body", attributes.build());
            } catch (Throwable ignored) { lost.incrementAndGet(); }
        }
        void finish(Throwable failure) {
            if (!finished.compareAndSet(false, true)) return;
            event(failure == null ? "RETURN" : "THROW", failure == null ? null : failure instanceof Error ? "ERROR" : "EXCEPTION");
            try {
                // Persist a content-free body witness on the actual node span as well as events.
                span.setAttribute("bank.workflow.tool.body.source", SOURCE)
                        .setAttribute("bank.workflow.tool.body.id", id)
                        .setAttribute("bank.workflow.tool.body.terminal", failure == null ? "RETURN" : "THROW")
                        .setAttribute("tool.name", name);
            } catch (Throwable ignored) { lost.incrementAndGet(); }
            // This is the existing counter's Workflow body source, never a kernel invocation claim.
            // When WorkflowLifecycleMeters is active as the single AGT-020 owner (ai.tool.execution.total),
            // avoid emitting a second tool execution counter on the same call chain.
            try {
                if (counter != null && execution != null && recording.getAsBoolean()
                        && !WorkflowLifecycleMeters.activeOrNoop().isRecordingActive())
                    counter.add(1, Attributes.builder().put("tool_name", name).build());
            } catch (Throwable ignored) { lost.incrementAndGet(); }
        }
    }
}
