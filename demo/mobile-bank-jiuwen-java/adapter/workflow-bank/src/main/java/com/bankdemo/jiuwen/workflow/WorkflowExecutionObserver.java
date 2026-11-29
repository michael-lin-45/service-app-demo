package com.bankdemo.jiuwen.workflow;

/** Server-side observation of a real node entry, independent of private handoff tokens. */
interface WorkflowExecutionObserver {
    Observation start(WorkflowRunScope scope, String nodeId, String executionId);
    /** The real synchronous child delegate has returned/thrown; never a parent success inference. */
    default void childReturned(WorkflowRunScope parent, String parentNodeId, Throwable failure, boolean cancelled) { }
    interface Observation extends AutoCloseable {
        /** Only the creating observer can supply its actual writable span. */
        default io.opentelemetry.api.trace.Span writableSpan() { return io.opentelemetry.api.trace.Span.getInvalid(); }
        void finish(boolean success);
        void close();
    }
    WorkflowExecutionObserver NONE = (scope, node, execution) -> new Observation() {
        public void finish(boolean success) { }
        public void close() { }
    };
}
