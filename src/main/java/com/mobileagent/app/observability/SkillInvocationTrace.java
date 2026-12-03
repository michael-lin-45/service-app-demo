package com.mobileagent.app.observability;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;

import java.util.Optional;

/** Owns the active Skill terminal for one L2 invocation, including asynchronous graph callbacks. */
public final class SkillInvocationTrace {
    public static final String METADATA_KEY = "bank.skill.invocation.trace";

    private final Context parent;
    private Span active;
    private boolean entered;
    private boolean closed;
    private Runnable recordSuccess;
    private Runnable recordFailure;

    public SkillInvocationTrace(Context parent) {
        this.parent = parent;
    }

    public static Optional<SkillInvocationTrace> from(RunnableConfig config) {
        return config == null ? Optional.empty() : config.metadata(METADATA_KEY)
                .filter(SkillInvocationTrace.class::isInstance)
                .map(SkillInvocationTrace.class::cast);
    }

    public synchronized void start(Tracer tracer, String skillName, Runnable onFailure) {
        if (closed || entered) {
            return;
        }
        entered = true;
        recordFailure = onFailure;
        if (tracer == null || !Span.fromContext(parent).getSpanContext().isValid()) {
            return;
        }
        active = tracer.spanBuilder("skill:" + skillName)
                .setSpanKind(SpanKind.INTERNAL)
                .setParent(parent)
                .setAttribute("ai.span.kind", "SKILL")
                .setAttribute("skill.name", skillName)
                .startSpan();
    }

    /** The SDK callback can precede a failure in the embedded result stream. */
    public synchronized void afterAgent(Runnable onSuccess) {
        if (entered && recordSuccess == null) {
            recordSuccess = onSuccess;
        }
    }

    public synchronized void complete() {
        Runnable terminal = recordSuccess;
        end(StatusCode.OK);
        if (terminal != null) {
            terminal.run();
        }
    }

    public synchronized void fail() {
        closed = true;
        Runnable terminal = recordFailure;
        end(StatusCode.ERROR);
        if (terminal != null) {
            terminal.run();
        }
    }

    public synchronized void close() {
        closed = true;
        end(StatusCode.UNSET);
    }

    private void end(StatusCode status) {
        entered = false;
        recordSuccess = null;
        recordFailure = null;
        if (active != null) {
            Span span = active;
            active = null;
            span.setStatus(status);
            span.end();
        }
    }
}
