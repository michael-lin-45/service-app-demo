package com.bankdemo.jiuwen.workflow;

/** Bound at the actual Core node entry; never populated from tool arguments. */
final class WorkflowToolExecutionContext {
    record Frame(WorkflowRunScope scope, String nodeId, String nodeExecutionId) { }
    private static final ThreadLocal<Frame> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<io.opentelemetry.api.trace.Span> WRITABLE = new ThreadLocal<>();
    interface Binding extends AutoCloseable { @Override void close(); }
    static Frame current() { return CURRENT.get(); }
    static io.opentelemetry.api.trace.Span writableSpan() {
        var span=WRITABLE.get();
        return span==null ? io.opentelemetry.api.trace.Span.getInvalid() : span;
    }
    static Binding bind(WorkflowRunScope scope, String node, String execution) {
        return bind(scope,node,execution,io.opentelemetry.api.trace.Span.getInvalid());
    }
    static Binding bind(WorkflowRunScope scope, String node, String execution, io.opentelemetry.api.trace.Span span) {
        Frame previous = CURRENT.get();
        var previousSpan=WRITABLE.get();
        CURRENT.set(new Frame(scope, node, execution));
        WRITABLE.set(span);
        Thread owner = Thread.currentThread();
        return () -> { if (Thread.currentThread() == owner) {
            if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
            if (previousSpan == null) WRITABLE.remove(); else WRITABLE.set(previousSpan);
        }};
    }
    private WorkflowToolExecutionContext() { }
}
