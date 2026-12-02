package com.mobileagent.app.observability;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;

import java.util.Optional;

/** Owns the active skill span for one L2 invocation, including asynchronous graph callbacks. */
public final class SkillInvocationTrace {
    public static final String METADATA_KEY = "bank.skill.invocation.trace";

    private final Context parent;
    private Span active;
    private boolean closed;

    public SkillInvocationTrace(Context parent) {
        this.parent = parent;
    }

    public static Optional<SkillInvocationTrace> from(RunnableConfig config) {
        return config == null ? Optional.empty() : config.metadata(METADATA_KEY)
                .filter(SkillInvocationTrace.class::isInstance)
                .map(SkillInvocationTrace.class::cast);
    }

    public synchronized void start(Tracer tracer, String skillName) {
        if (closed || active != null || tracer == null || !Span.fromContext(parent).getSpanContext().isValid()) {
            return;
        }
        active = tracer.spanBuilder("skill:" + skillName)
                .setSpanKind(SpanKind.INTERNAL)
                .setParent(parent)
                .setAttribute("ai.span.kind", "SKILL")
                .setAttribute("skill.name", skillName)
                .startSpan();
    }

    public synchronized void complete() {
        end(StatusCode.OK);
    }

    public synchronized void fail() {
        closed = true;
        end(StatusCode.ERROR);
    }

    public synchronized void close() {
        closed = true;
        end(StatusCode.UNSET);
    }

    private void end(StatusCode status) {
        if (active != null) {
            Span span = active;
            active = null;
            span.setStatus(status);
            span.end();
        }
    }
}
