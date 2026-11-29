/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.component.End;
import com.openjiuwen.core.workflow.component.Start;
import com.openjiuwen.core.workflow.component.tool.ToolComponent;
import com.openjiuwen.core.workflow.component.tool.ToolComponentConfig;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Compiles a real Core {@link Workflow} from the same immutable {@link WorkflowPlan}
 * whose canonical export is produced by {@link WorkflowDefinitionExporter} (Task 2).
 *
 * <p>Every run compiles a fresh Core execution instance; the plan hash never contains
 * run identity. Malformed plans - duplicate ids, unknown edge targets, cycles, plain
 * parallel joins, or a stale compiled snapshot - are rejected before execution.</p>
 */
public final class WorkflowPlanCompiler {

    /** Resolves a plan tool name to the real registered Core tool. */
    public interface ToolResolver extends Function<String, Tool> { }

    /** Compiled execution instance; bound to exactly one plan hash. */
    public static final class CompiledBankWorkflow {
        private final Workflow workflow;
        private final String planHash;
        private final WorkflowRunContext runContext;

        CompiledBankWorkflow(Workflow workflow, String planHash, WorkflowRunContext runContext) {
            this.workflow = workflow;
            this.planHash = planHash;
            this.runContext = runContext;
        }

        public String planHash() { return planHash; }

        public WorkflowRunContext runContext() { return runContext; }

        /** Executes this compiled instance; a snapshot bound to a different plan is rejected. */
        public WorkflowOutput execute(Map<String, Object> businessInput, String expectedPlanHash) {
            if (!Objects.equals(planHash, expectedPlanHash)) {
                throw new IllegalArgumentException("COMPILED_SNAPSHOT_STALE");
            }
            return workflow.invoke(businessInput, runContext.session(), null);
        }
    }

    private final ToolResolver toolResolver;
    private final P10FixtureSeam fixture;
    private final SharedProductKnowledgeClient sharedKnowledge;
    private final ProductInterpretationModel productInterpretation;
    private final java.util.function.Function<String, WorkflowPlan> childPlanResolver;

    public WorkflowPlanCompiler(ToolResolver toolResolver) {
        this(toolResolver, childGraphId -> null);
    }

    public WorkflowPlanCompiler(ToolResolver toolResolver,
            java.util.function.Function<String, WorkflowPlan> childPlanResolver) {
        this(toolResolver, childPlanResolver, null);
    }

    WorkflowPlanCompiler(ToolResolver toolResolver, java.util.function.Function<String, WorkflowPlan> childPlanResolver,
                         P10FixtureSeam fixture) {
        this(toolResolver, childPlanResolver, fixture, null);
    }

    WorkflowPlanCompiler(ToolResolver toolResolver, java.util.function.Function<String, WorkflowPlan> childPlanResolver,
                         P10FixtureSeam fixture, SharedProductKnowledgeClient sharedKnowledge) {
        this(toolResolver, childPlanResolver, fixture, sharedKnowledge, null);
    }

    WorkflowPlanCompiler(ToolResolver toolResolver, java.util.function.Function<String, WorkflowPlan> childPlanResolver,
                         P10FixtureSeam fixture, SharedProductKnowledgeClient sharedKnowledge,
                         ProductInterpretationModel productInterpretation) {
        this.fixture = fixture;
        this.sharedKnowledge = sharedKnowledge;
        this.productInterpretation = productInterpretation;
        this.toolResolver = Objects.requireNonNull(toolResolver, "toolResolver");
        this.childPlanResolver = Objects.requireNonNull(childPlanResolver, "childPlanResolver");
    }

    /** Retains every compiler binding; decorates only actual supported LocalFunction bodies. */
    WorkflowPlanCompiler withObservedTools(WorkflowToolBodyObservation observation) {
        return new WorkflowPlanCompiler(name -> observation.wrap(toolResolver.apply(name)),
                childPlanResolver, fixture, sharedKnowledge, productInterpretation);
    }

    /** @return a fresh Core Workflow compiled from the plan for this run */
    public CompiledBankWorkflow compile(WorkflowPlan plan, WorkflowRunContext runContext) {
        return new CompiledBankWorkflow(compileCore(plan, runContext, 0),
                WorkflowDefinitionExporter.planHash(plan), runContext);
    }

    private Workflow compileCore(WorkflowPlan plan, WorkflowRunContext runContext, int depth) {
        if (depth > 4) {
            throw new IllegalArgumentException("SUB_WORKFLOW_DEPTH_EXCEEDED");
        }
        validate(plan);
        Workflow workflow = new Workflow(WorkflowCard.builder()
                .id(plan.graphId()).name(plan.graphId()).version(plan.version()).build());
        for (WorkflowPlan.PlanNode node : plan.nodes()) {
            switch (node.kind()) {
                // The start node publishes the workflow-level inputs it names; without a
                // mapping its output stays empty and downstream ${start.x} refs resolve
                // to null (Core test convention: start maps root fields explicitly).
                case START -> workflow.setStartComp(node.id(), new Start(),
                        node.inputsTemplate() == null ? null
                                : new java.util.LinkedHashMap<>(node.inputsTemplate()));
                // The end-ness comes from setEndComp registration; the component is a
                // pass-through so the mapped upstream output becomes the run result
                // (same shape as the Core workflow regression tests).
                case END -> workflow.setEndComp(node.id(), new PassThroughComponent(),
                        node.inputsTemplate() == null ? Map.of() : node.inputsTemplate(), null);
                case TOOL -> {
                    ToolComponentConfig config = new ToolComponentConfig();
                    config.setToolId(node.toolName());
                    workflow.addWorkflowComp(node.id(), new ToolComponent(config).bindTool(
                            Objects.requireNonNull(toolResolver.apply(node.toolName()),
                                    "tool not registered: " + node.toolName())),
                            node.inputsTemplate() == null ? null
                                    : new java.util.LinkedHashMap<>(node.inputsTemplate()),
                            null);
                }
                case TRANSFORM, ROUTER -> workflow.addWorkflowComp(node.id(), new BankWorkflowComponents(node.action(), fixture, sharedKnowledge, productInterpretation),
                        node.inputsTemplate() == null ? Map.of() : node.inputsTemplate(), null);
                case SUB_WORKFLOW -> {
                    WorkflowPlan child = childPlanResolver.apply(node.childGraphId());
                    if (child == null) {
                        throw new IllegalArgumentException("CHILD_PLAN_UNKNOWN: " + node.childGraphId());
                    }
                    // The child compiles from the same immutable registry entry and runs
                    // inside this session; parentage stays a property of the run layer.
                    workflow.addWorkflowComp(node.id(),
                            new com.openjiuwen.core.workflow.component.SubWorkflowComponentImpl(
                                    compileCore(child, runContext, depth + 1)),
                            node.inputsTemplate() == null ? null
                                    : new java.util.LinkedHashMap<>(node.inputsTemplate()),
                            null);
                }
                default -> throw new IllegalArgumentException("unknown kind: " + node.kind());
            }
        }
        connect(workflow, plan);
        return workflow;
    }

    /**
     * Observed compilation: wraps every real component with {@link ObservedWorkflowNode}
     * and injects, into each target's input mapping, the reserved key that carries the
     * upstream transfer token through the real Core data mapping. The plan itself stays
     * untouched; the exported definition is unaffected.
     */
    public CompiledBankWorkflow compileObserved(WorkflowPlan plan, WorkflowRunScope scope,
            EdgeTransferRegistry registry, List<ObservedWorkflowNode.NodeEvidence> evidenceSink,
            List<EdgeTransferRegistry.Claim> claimSink, Object session) {
        return compileObserved(plan, scope, registry, evidenceSink, claimSink, session, new LinkedHashMap<>());
    }

    public record RunDefinition(WorkflowPlan plan, WorkflowRunScope scope, String parentNodeId) { }

    public CompiledBankWorkflow compileObserved(WorkflowPlan plan, WorkflowRunScope scope,
            EdgeTransferRegistry registry, List<ObservedWorkflowNode.NodeEvidence> evidenceSink,
            List<EdgeTransferRegistry.Claim> claimSink, Object session, Map<String, RunDefinition> runs) {
        return compileObserved(plan, scope, registry, evidenceSink, claimSink, session, runs, WorkflowExecutionObserver.NONE);
    }

    CompiledBankWorkflow compileObserved(WorkflowPlan plan, WorkflowRunScope scope,
            EdgeTransferRegistry registry, List<ObservedWorkflowNode.NodeEvidence> evidenceSink,
            List<EdgeTransferRegistry.Claim> claimSink, Object session, Map<String, RunDefinition> runs,
            WorkflowExecutionObserver observer) {
        return compileObserved(plan, scope, registry, evidenceSink, claimSink, session, runs, observer, null);
    }

    CompiledBankWorkflow compileObserved(WorkflowPlan plan, WorkflowRunScope scope,
            EdgeTransferRegistry registry, List<ObservedWorkflowNode.NodeEvidence> evidenceSink,
            List<EdgeTransferRegistry.Claim> claimSink, Object session, Map<String, RunDefinition> runs,
            WorkflowExecutionObserver observer, WorkflowBusinessResultCapture businessResultCapture) {
        // Product stages are bounded at 35s extraction + 15s RAG + 30s supplement;
        // this one graph needs a finite budget above their sum, rather than Core's 60s default.
        if (BankWorkflowPlans.PRODUCT.equals(plan.graphId()) && "2.0.0".equals(plan.version())
                && session instanceof com.openjiuwen.core.session.BaseSession base && base.config() != null) {
            base.config().setEnvs(Map.of(com.openjiuwen.core.session.constants.SessionConstants.WORKFLOW_EXECUTE_TIMEOUT, 90.0));
        }
        Workflow workflow = compileObservedCore(plan, scope, registry, evidenceSink, claimSink, 0, runs, null,
                observer, businessResultCapture);
        return new CompiledBankWorkflow(workflow, WorkflowDefinitionExporter.planHash(plan),
                new WorkflowRunContext(scope.runId(), scope.parentRunId(), session));
    }

    private Workflow compileObservedCore(WorkflowPlan plan, WorkflowRunScope scope,
            EdgeTransferRegistry registry, List<ObservedWorkflowNode.NodeEvidence> evidenceSink,
            List<EdgeTransferRegistry.Claim> claimSink, int depth, Map<String, RunDefinition> runs,
            String parentNodeId, WorkflowExecutionObserver observer,
            WorkflowBusinessResultCapture businessResultCapture) {
        if (depth > 4) {
            throw new IllegalArgumentException("SUB_WORKFLOW_DEPTH_EXCEEDED");
        }
        validate(plan);
        runs.put(scope.runId(), new RunDefinition(plan, scope, parentNodeId));
        Map<String, List<String>> downstream = new HashMap<>();
        for (WorkflowPlan.PlanEdge edge : plan.edges()) {
            downstream.computeIfAbsent(edge.from(), key -> new ArrayList<>()).add(edge.to());
        }
        Workflow workflow = new Workflow(WorkflowCard.builder()
                .id(plan.graphId()).name(plan.graphId()).version(plan.version()).build());
        for (WorkflowPlan.PlanNode node : plan.nodes()) {
            List<String> targets = downstream.getOrDefault(node.id(), List.of());
            var route = plan.routes().stream().filter(value -> value.from().equals(node.id())).findFirst().orElse(null);
            Map<String, String> template = node.inputsTemplate() == null
                    ? new LinkedHashMap<>() : new LinkedHashMap<>(node.inputsTemplate());
            // Token handoff key: this node receives the upstream token through the real
            // data mapping; the suffix names the source so the claim is exact.
            for (WorkflowPlan.PlanEdge edge : plan.edges()) {
                if (edge.to().equals(node.id())) {
                    template.put(EdgeTransferRegistry.TOKEN_KEY_PREFIX + edge.from(),
                            "${" + edge.from() + "." + EdgeTransferRegistry.TOKEN_KEY_PREFIX + node.id() + "}");
                }
            }
            if (node.kind() == WorkflowPlan.Kind.END) {
                // End keeps its response mapping; observed end also claims and strips
                // inbound tokens (the key was injected above like any other node).
                workflow.setEndComp(node.id(),
                        new ObservedWorkflowNode(scope, registry, node.id(), node.kind(),
                                new PassThroughComponent(), targets, evidenceSink, claimSink, observer, route,
                                businessResultCapture, node.toolName()),
                        template, null);
                continue;
            }
            com.openjiuwen.core.workflow.ComponentComposable delegate = switch (node.kind()) {
                case START -> new Start();
                case TOOL -> {
                    ToolComponentConfig config = new ToolComponentConfig();
                    config.setToolId(node.toolName());
                    yield new ToolComponent(config).bindTool(Objects.requireNonNull(
                            toolResolver.apply(node.toolName()),
                            "tool not registered: " + node.toolName()));
                }
                case TRANSFORM, ROUTER -> new BankWorkflowComponents(node.action(), fixture, sharedKnowledge, productInterpretation);
                case SUB_WORKFLOW -> {
                    WorkflowPlan child = childPlanResolver.apply(node.childGraphId());
                    if (child == null) {
                        throw new IllegalArgumentException("CHILD_PLAN_UNKNOWN: " + node.childGraphId());
                    }
                    // The child run id must be unique per parent run: deterministic
                    // node-id naming would route two parallel wealth runs into the same
                    // registry bucket and destroy each other's edge evidence on release.
                    yield new com.openjiuwen.core.workflow.component.SubWorkflowComponentImpl(
                            compileObservedCore(child, scope.child("wfrun-child-" + node.id()
                                    + "-" + java.util.UUID.randomUUID()),
                                    registry, evidenceSink, claimSink, depth + 1, runs, node.id(), observer,
                                    businessResultCapture));
                }
                default -> throw new IllegalArgumentException("unknown kind: " + node.kind());
            };
            if (node.kind() == WorkflowPlan.Kind.START) {
                workflow.setStartComp(node.id(),
                        new ObservedWorkflowNode(scope, registry, node.id(), node.kind(),
                                delegate, targets, evidenceSink, claimSink, observer, route,
                                businessResultCapture, node.toolName()), template);
            } else {
                workflow.addWorkflowComp(node.id(),
                        new ObservedWorkflowNode(scope, registry, node.id(), node.kind(),
                                delegate, targets, evidenceSink, claimSink, observer, route,
                                businessResultCapture, node.toolName()), template, null);
            }
        }
        connect(workflow, plan);
        return workflow;
    }

    private static void connect(Workflow workflow, WorkflowPlan plan) {
        for (var edge : plan.edges()) {
            if (plan.routes().stream().noneMatch(route -> route.from().equals(edge.from()))) workflow.addConnection(edge.from(), edge.to());
        }
        for (var route : plan.routes()) {
            workflow.addConditionalConnection(route.from(), (Function<Object,Object>) session -> route.select(
                    ((com.openjiuwen.core.session.internal.RouterSession) session).getGlobalState(route.statePath())));
        }
    }

    /** Structural validation shared by compile and any snapshot rebuild. */
    static void validate(WorkflowPlan plan) {
        Set<String> ids = new HashSet<>();
        for (WorkflowPlan.PlanNode node : plan.nodes()) {
            if (!ids.add(node.id())) {
                throw new IllegalArgumentException("DUPLICATE_NODE: " + node.id());
            }
        }
        long starts = plan.nodes().stream().filter(node -> node.kind() == WorkflowPlan.Kind.START).count();
        if (starts != 1) {
            throw new IllegalArgumentException("EXACTLY_ONE_START_REQUIRED");
        }
        if (plan.nodes().stream().noneMatch(node -> node.kind() == WorkflowPlan.Kind.END)) {
            throw new IllegalArgumentException("END_REQUIRED");
        }
        Map<String, Integer> incoming = new HashMap<>();
        for (WorkflowPlan.PlanEdge edge : plan.edges()) {
            if (!ids.contains(edge.from()) || !ids.contains(edge.to())) {
                throw new IllegalArgumentException("UNKNOWN_EDGE_TARGET: " + edge.from() + "->" + edge.to());
            }
            if (edge.from().equals(edge.to())) {
                throw new IllegalArgumentException("SELF_EDGE: " + edge.from());
            }
            incoming.merge(edge.to(), 1, Integer::sum);
        }
        Set<String> routers = new HashSet<>();
        for (var route : plan.routes()) {
            if (!routers.add(route.from()) || !ids.contains(route.from()) || route.cases().isEmpty()
                    || route.statePath() == null || !route.statePath().startsWith(route.from() + ".")
                    || route.targets().size() != route.cases().size() + 1 || !ids.containsAll(route.targets())) {
                throw new IllegalArgumentException("EXCLUSIVE_ROUTE_INVALID");
            }
            Set<String> outgoing = new HashSet<>();
            plan.edges().stream().filter(edge -> edge.from().equals(route.from())).forEach(edge -> outgoing.add(edge.to()));
            if (!outgoing.equals(route.targets())) throw new IllegalArgumentException("EXCLUSIVE_ROUTE_EDGE_MISMATCH");
        }
        for (Map.Entry<String, Integer> entry : incoming.entrySet()) {
            if (entry.getValue() > 1 && !exclusiveMerge(plan, entry.getKey())) {
                throw new IllegalArgumentException("PARALLEL_JOIN_UNSUPPORTED: " + entry.getKey());
            }
        }
        requireAcyclic(plan);
    }

    private static boolean exclusiveMerge(WorkflowPlan plan, String merge) {
        var predecessors = plan.edges().stream().filter(edge -> edge.to().equals(merge)).map(WorkflowPlan.PlanEdge::from).toList();
        for (var route : plan.routes()) {
            var branches = new HashSet<String>();
            boolean proven = true;
            for (String predecessor : predecessors) {
                var origins = route.targets().stream().filter(target -> reaches(plan, target, predecessor, merge, new HashSet<>())).toList();
                if (origins.size() != 1 || !branches.add(origins.get(0))) { proven = false; break; }
            }
            if (proven) return true;
        }
        return false;
    }

    private static boolean reaches(WorkflowPlan plan, String node, String target, String stop, Set<String> visited) {
        if (node.equals(target)) return true;
        if (node.equals(stop) || !visited.add(node)) return false;
        return plan.edges().stream().filter(edge -> edge.from().equals(node))
                .anyMatch(edge -> reaches(plan, edge.to(), target, stop, visited));
    }

    private static void requireAcyclic(WorkflowPlan plan) {
        Map<String, List<String>> adjacency = new HashMap<>();
        for (WorkflowPlan.PlanEdge edge : plan.edges()) {
            adjacency.computeIfAbsent(edge.from(), key -> new ArrayList<>()).add(edge.to());
        }
        Set<String> visiting = new HashSet<>();
        Set<String> done = new HashSet<>();
        for (WorkflowPlan.PlanNode node : plan.nodes()) {
            if (hasCycle(node.id(), adjacency, visiting, done)) {
                throw new IllegalArgumentException("CYCLE_REJECTED");
            }
        }
    }

    /** Pass-through end component: returns its mapped inputs as the node output. */
    private static final class PassThroughComponent extends com.openjiuwen.core.workflow.WorkflowComponent {
        @Override
        public Object invoke(Object inputs, com.openjiuwen.core.session.NodeSessionApi session,
                com.openjiuwen.core.context.ModelContext context) {
            return inputs;
        }
    }

    private static boolean hasCycle(String id, Map<String, List<String>> adjacency,
            Set<String> visiting, Set<String> done) {
        if (done.contains(id)) {
            return false;
        }
        if (!visiting.add(id)) {
            return true;
        }
        for (String next : adjacency.getOrDefault(id, List.of())) {
            if (hasCycle(next, adjacency, visiting, done)) {
                return true;
            }
        }
        visiting.remove(id);
        done.add(id);
        return false;
    }
}
