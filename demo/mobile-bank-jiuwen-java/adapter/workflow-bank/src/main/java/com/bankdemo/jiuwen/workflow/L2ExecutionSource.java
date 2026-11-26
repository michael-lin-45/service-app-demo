package com.bankdemo.jiuwen.workflow;

/** Annotates the existing real business-role span; emits no invented SDK Agent sample. */
final class L2ExecutionSource {
    static void workflowService(WorkflowRequestContext request) {
        try {
            var span = io.opentelemetry.api.trace.Span.fromContext(request.observationContext());
            span.setAttribute("bank.execution.source", "CORE_WORKFLOW_L2_SERVICE_V1")
                    .setAttribute("bank.sdk.agent.lifecycle.state", "NOT_EMITTED")
                    .setAttribute("bank.sdk.agent.lifecycle.reason", "SDK_AGENT_API_NOT_INVOKED");
        } catch (RuntimeException ignored) { }
    }
    private L2ExecutionSource() { }
}
