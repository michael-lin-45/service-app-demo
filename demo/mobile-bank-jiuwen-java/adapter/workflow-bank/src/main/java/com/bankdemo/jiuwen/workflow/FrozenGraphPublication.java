package com.bankdemo.jiuwen.workflow;

import java.util.List;

/** Local durable provenance; only the existing graph API's four execution fields go on the wire. */
public record FrozenGraphPublication(WorkflowRunScope scope, String graphId, String contentHash,
        String canonicalDefinition, String runOutcome, String parentNodeExecutionId,
        String finishedAt, List<ObservedWorkflowNode.NodeEvidence> executions,
        List<EdgeTransferRegistry.Claim> transfers) {
    public FrozenGraphPublication {
        executions = List.copyOf(executions);
        transfers = List.copyOf(transfers);
    }
}
