/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.graph.Executable;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.workflow.ComponentComposable;
import com.openjiuwen.core.workflow.WorkflowComponent;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Adapter wrapper around one real Core node (Task 4, WF-07/08).
 *
 * <p>The private transfer token travels only inside the workflow data plane: after the
 * real delegate succeeds, the wrapper attaches one token per outbound edge under the
 * reserved key in the node OUTPUT; the compiler adds the matching key to the target's
 * input mapping, so the token really arrives through the Core data mapping. On invoke
 * the downstream wrapper claims the token it actually received (exactly once, exact
 * run/from/to), strips every reserved key before the delegate runs, and records
 * evidence. The end node's result mapping drops the keys, so tokens never reach
 * exported results, SSE or logs. Failures record evidence and rethrow.</p>
 */
public final class ObservedWorkflowNode extends WorkflowComponent<Object, Object> {

    /** Evidence of one real node execution. */
    public record NodeEvidence(String runId, String nodeId, String kind, boolean success,
                               List<String> issuedEdges, String executionId, String finishedAt) {
        public NodeEvidence { issuedEdges = List.copyOf(issuedEdges); }
    }

    private final WorkflowRunScope scope;
    private final EdgeTransferRegistry registry;
    private final String nodeId;
    private final WorkflowPlan.Kind kind;
    private final com.openjiuwen.core.workflow.ComponentComposable delegate;
    private final List<String> downstreamNodeIds;
    private final List<NodeEvidence> evidenceSink;
    private final List<EdgeTransferRegistry.Claim> claimSink;
    private final WorkflowExecutionObserver observer;
    private final WorkflowPlan.Route route;
    private final WorkflowBusinessResultCapture businessResultCapture;
    private final String toolName;

    public ObservedWorkflowNode(WorkflowRunScope scope, EdgeTransferRegistry registry, String nodeId,
            WorkflowPlan.Kind kind, ComponentComposable delegate, List<String> downstreamNodeIds,
            List<NodeEvidence> evidenceSink, List<EdgeTransferRegistry.Claim> claimSink) {
        this(scope, registry, nodeId, kind, delegate, downstreamNodeIds, evidenceSink, claimSink, WorkflowExecutionObserver.NONE);
    }

    ObservedWorkflowNode(WorkflowRunScope scope, EdgeTransferRegistry registry, String nodeId,
            WorkflowPlan.Kind kind, ComponentComposable delegate, List<String> downstreamNodeIds,
            List<NodeEvidence> evidenceSink, List<EdgeTransferRegistry.Claim> claimSink, WorkflowExecutionObserver observer) {
        this(scope, registry, nodeId, kind, delegate, downstreamNodeIds, evidenceSink, claimSink, observer, null);
    }

    ObservedWorkflowNode(WorkflowRunScope scope, EdgeTransferRegistry registry, String nodeId,
            WorkflowPlan.Kind kind, ComponentComposable delegate, List<String> downstreamNodeIds,
            List<NodeEvidence> evidenceSink, List<EdgeTransferRegistry.Claim> claimSink, WorkflowExecutionObserver observer,
            WorkflowPlan.Route route) {
        this(scope, registry, nodeId, kind, delegate, downstreamNodeIds, evidenceSink, claimSink,
                observer, route, null, null);
    }

    ObservedWorkflowNode(WorkflowRunScope scope, EdgeTransferRegistry registry, String nodeId,
            WorkflowPlan.Kind kind, ComponentComposable delegate, List<String> downstreamNodeIds,
            List<NodeEvidence> evidenceSink, List<EdgeTransferRegistry.Claim> claimSink, WorkflowExecutionObserver observer,
            WorkflowPlan.Route route, WorkflowBusinessResultCapture businessResultCapture, String toolName) {
        this.scope = Objects.requireNonNull(scope, "scope");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.nodeId = Objects.requireNonNull(nodeId, "nodeId");
        this.kind = Objects.requireNonNull(kind, "kind");
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.downstreamNodeIds = List.copyOf(downstreamNodeIds);
        this.evidenceSink = evidenceSink;
        this.claimSink = claimSink;
        this.observer = observer;
        this.route = route;
        this.businessResultCapture = businessResultCapture;
        this.toolName = toolName;
    }

    @Override
    public boolean graphInvoker() {
        return delegate.toExecutable().graphInvoker();
    }

    @Override
    public Object onInvoke(Object inputs, BaseSession session, Object... kwargs) {
        String executionId = "wfexec-" + java.util.UUID.randomUUID();
        registry.entered(scope.runId(), nodeId);
        Object handoffInputs = graphInvoker() && inputs instanceof Map<?,?> map ? map.get("inputs") : inputs;
        claimInbound(handoffInputs, executionId);
        boolean success;
        var observation = observer.start(scope, nodeId, executionId);
        try (var bodyContext = WorkflowToolExecutionContext.bind(scope, nodeId, executionId, observation.writableSpan())) {
            // Concrete components execute through their compiled executable; the
            // ComponentComposable surface itself does not expose invoke().
            @SuppressWarnings("unchecked")
            Executable<Object, Object> executable = (Executable<Object, Object>) delegate.toExecutable();
            Object cleanInputs = stripTokensDeep(inputs);
            WorkflowModelIo.writeJson(observation.writableSpan(), "graph.node.input", cleanInputs);
            Object output = executable.onInvoke(cleanInputs, session, kwargs);
            WorkflowModelIo.writeJson(observation.writableSpan(), "graph.node.output", output);
            if (kind == WorkflowPlan.Kind.SUB_WORKFLOW) childReturned(null, session);
            java.time.Instant resultReturnedAtUtc = java.time.Instant.now();
            if (kind == WorkflowPlan.Kind.TOOL && output instanceof Map<?,?> result
                    && result.get("errCode") instanceof Number code && code.intValue() != 0) {
                // Core intentionally catches tool exceptions into this envelope. A
                // technically returned object is not a successfully executed node.
                throw new IllegalStateException("WORKFLOW_TOOL_EXECUTION_FAILED");
            }
            if (businessResultCapture != null && (kind == WorkflowPlan.Kind.TOOL
                    || (kind == WorkflowPlan.Kind.ROUTER || kind == WorkflowPlan.Kind.TRANSFORM)
                    && "select_product".equals(nodeId))) {
                try {
                    if (kind == WorkflowPlan.Kind.TOOL) {
                        businessResultCapture.recordToolResult(nodeId, toolName, executionId, output, resultReturnedAtUtc);
                    } else {
                        businessResultCapture.recordProductExplanation(nodeId, executionId, output, resultReturnedAtUtc);
                    }
                } catch (RuntimeException captureFailure) {
                    org.slf4j.LoggerFactory.getLogger(ObservedWorkflowNode.class)
                            .warn("WORKFLOW_BUSINESS_RESULT_CAPTURE_FAILED");
                }
            }
            success = true;
            List<String> selected = downstreamNodeIds;
            if (route != null) {
                String field = route.statePath().substring(nodeId.length() + 1);
                selected = List.of(route.select(output instanceof Map<?,?> map ? map.get(field) : null));
            }
            Object enriched = attachOutbound(output, executionId, selected);
            List<String> issued = selected.isEmpty() || !(output instanceof Map<?, ?>)
                    ? List.of()
                    : issuedEdges(selected);
            record(success, issued, executionId);
            observation.finish(true);
            return enriched;
        } catch (RuntimeException | Error failure) {
            if (kind == WorkflowPlan.Kind.SUB_WORKFLOW) childReturned(failure, session);
            record(false, List.of(), executionId);
            observation.finish(false);
            throw failure;
        } finally {
            observation.close();
        }
    }

    private void childReturned(Throwable failure, BaseSession session) {
        try {
            var cancellation = failure == null ? null : com.openjiuwen.core.session.WorkflowCancellation.from(session);
            observer.childReturned(scope, nodeId, failure, cancellation != null && cancellation.isCancelled());
        } catch (RuntimeException observationFailure) {
            // A missing lifecycle source cannot replace the real delegate result/cause.
            org.slf4j.LoggerFactory.getLogger(ObservedWorkflowNode.class).warn("WORKFLOW_CHILD_LIFECYCLE_OBSERVATION_FAILED");
        }
    }

    private List<String> issuedEdges(List<String> selected) {
        List<String> issued = new ArrayList<>();
        for (String downstream : selected) {
            issued.add(nodeId + "->" + downstream);
        }
        return issued;
    }

    /** Attaches one fresh token per outbound edge onto a copy of the node output. */
    private Object attachOutbound(Object output, String executionId, List<String> selected) {
        if (selected.isEmpty() || !(output instanceof Map<?, ?> map)) {
            return output;
        }
        Map<String, Object> attached = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            attached.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        for (String downstream : selected) {
            String token = registry.issue(scope.runId(), nodeId, downstream, executionId);
            attached.put(EdgeTransferRegistry.TOKEN_KEY_PREFIX + downstream, token);
        }
        return attached;
    }

    /** Claims the token that really arrived in the mapped inputs, then forgets it. */
    private void claimInbound(Object inputs, String executionId) {
        if (claimSink == null || !(inputs instanceof Map<?, ?> map)) {
            return;
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            if (!key.startsWith(EdgeTransferRegistry.TOKEN_KEY_PREFIX)) {
                continue;
            }
            String from = key.substring(EdgeTransferRegistry.TOKEN_KEY_PREFIX.length());
            Object token = entry.getValue();
            // A null input from a mutually exclusive, never-entered branch is not
            // missing telemetry. An entered source with a missing token remains unknown.
            if (token == null && !registry.hasEntered(scope.runId(), from)) continue;
            EdgeTransferRegistry.Claim claim = registry.claim(scope.runId(), from, nodeId,
                    token instanceof String value ? value : null, executionId);
            synchronized (claimSink) {
                claimSink.add(claim);
            }
        }
    }

    private void record(boolean success, List<String> issued, String executionId) {
        if (evidenceSink != null) {
            synchronized (evidenceSink) {
                evidenceSink.add(new NodeEvidence(scope.runId(), nodeId, kind.name(), success, issued, executionId, java.time.Instant.now().toString()));
            }
        }
    }

    /**
     * Removes inbound private tokens everywhere: top-level keys and any nested value,
     * because a template reference like {@code ${node}} carries the whole upstream
     * output (token included) into the downstream inputs.
     */
    static Object stripTokensDeep(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> clean = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (key.startsWith(EdgeTransferRegistry.TOKEN_KEY_PREFIX)) {
                    continue;
                }
                clean.put(key, stripTokensDeep(entry.getValue()));
            }
            return clean;
        }
        if (value instanceof List<?> list) {
            List<Object> clean = new ArrayList<>();
            for (Object item : list) {
                clean.add(stripTokensDeep(item));
            }
            return clean;
        }
        return value;
    }

    /** Removes inbound private tokens; the run layer already consumed them. */
    static Object stripTokens(Object inputs) {
        if (!(inputs instanceof Map<?, ?> map)) {
            return inputs;
        }
        boolean changed = false;
        Map<String, Object> clean = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            if (key.startsWith(EdgeTransferRegistry.TOKEN_KEY_PREFIX)) {
                changed = true;
                continue;
            }
            clean.put(key, entry.getValue());
        }
        return changed ? clean : inputs;
    }
}
