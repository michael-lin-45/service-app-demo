/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One immutable bank Workflow plan (79 native-graph design, Task 2).
 *
 * <p>The same instance is the single input for Core Workflow compilation AND for the
 * canonical graph-definition export, so the executed graph and the published definition
 * can never diverge. The plan carries business structure only - no run identity, no
 * model names, no prompts, no credentials, no account samples.</p>
 *
 * @since 0.1.17
 */
public final class WorkflowPlan {

    /** Node kinds the deterministic bank graphs are built from. */
    public enum Kind { START, TOOL, SUB_WORKFLOW, TRANSFORM, ROUTER, END }

    /**
     * One node of the plan. {@code inputsTemplate} carries the End node's response
     * mapping ({@code ${nodeId.field}} references into upstream outputs) - business
     * structure, exported verbatim, never a prompt or model text.
     */
    public record PlanNode(String id, Kind kind, String toolName, String childGraphId,
                           String description, Map<String, String> inputsTemplate, String action) {

        public PlanNode(String id, Kind kind, String toolName, String childGraphId,
                String description, Map<String, String> inputsTemplate) {
            this(id, kind, toolName, childGraphId, description, inputsTemplate, null);
        }

        public PlanNode {
            inputsTemplate = inputsTemplate == null ? null : Map.copyOf(inputsTemplate);
        }

        /** Derived node carrying an input mapping (tool fields or the sub-workflow inputs). */
        public PlanNode withInputs(Map<String, String> inputsTemplate) {
            return new PlanNode(id, kind, toolName, childGraphId, description, inputsTemplate, action);
        }
    }

    /** One directed data edge. */
    public record PlanEdge(String from, String to) { }

    /** Exclusive selection consumed by both the real compiler and canonical export. */
    public record Route(String from, String statePath, Map<String, String> cases, String defaultTarget) {
        public Route { cases = Map.copyOf(cases); }
        public String select(Object value) { return cases.getOrDefault(String.valueOf(value), defaultTarget); }
        public java.util.Set<String> targets() {
            var values = new java.util.HashSet<>(cases.values());
            values.add(defaultTarget);
            return java.util.Set.copyOf(values);
        }
    }

    private final String graphId;
    private final long revision;
    private final String version;
    private final String sampleOrigin;
    private final List<PlanNode> nodes;
    private final List<PlanEdge> edges;
    private final List<Route> routes;

    private WorkflowPlan(Builder builder) {
        this.graphId = Objects.requireNonNull(builder.graphId, "graphId");
        this.revision = builder.revision;
        this.version = Objects.requireNonNull(builder.version, "version");
        this.sampleOrigin = builder.sampleOrigin;
        this.nodes = List.copyOf(builder.nodes);
        this.edges = List.copyOf(builder.edges);
        this.routes = List.copyOf(builder.routes);
    }

    /** Non-null only for the GRF-07 executable boundary fixture. */
    public String sampleOrigin() { return sampleOrigin; }

    public String graphId() { return graphId; }

    public long revision() { return revision; }

    public String version() { return version; }

    public List<PlanNode> nodes() { return nodes; }

    public List<PlanEdge> edges() { return edges; }
    public List<Route> routes() { return routes; }

    public static Builder builder() {
        return new Builder();
    }

    /** Mutable assembly phase; {@link #build()} freezes the plan. */
    public static final class Builder {
        private String graphId;
        private long revision = 1;
        private String version = "1";
        private String sampleOrigin;
        private final java.util.ArrayList<PlanNode> nodes = new java.util.ArrayList<>();
        private final java.util.ArrayList<PlanEdge> edges = new java.util.ArrayList<>();
        private final java.util.ArrayList<Route> routes = new java.util.ArrayList<>();

        public Builder graphId(String graphId) { this.graphId = graphId; return this; }

        public Builder revision(long revision) { this.revision = revision; return this; }

        public Builder version(String version) { this.version = version; return this; }

    public Builder sampleOrigin(String sampleOrigin) { this.sampleOrigin = sampleOrigin; return this; }

        public Builder node(PlanNode node) { nodes.add(Objects.requireNonNull(node)); return this; }

        public Builder edge(String from, String to) { edges.add(new PlanEdge(from, to)); return this; }
        public Builder route(String from, String statePath, Map<String,String> cases, String defaultTarget) {
            var route = new Route(from, statePath, cases, defaultTarget);
            routes.add(route);
            route.targets().stream().sorted().forEach(target -> edges.add(new PlanEdge(from, target)));
            return this;
        }

        public WorkflowPlan build() {
            return new WorkflowPlan(this);
        }
    }

    /** Convenience for tests and plan fixtures. */
    public static PlanNode node(String id, Kind kind) {
        return new PlanNode(id, kind, null, null, null, null);
    }

    public static PlanNode toolNode(String id, String toolName) {
        return new PlanNode(id, Kind.TOOL, toolName, null, null, null);
    }

    public static PlanNode subWorkflowNode(String id, String childGraphId) {
        return new PlanNode(id, Kind.SUB_WORKFLOW, null, childGraphId, null, null);
    }

    public static PlanNode actionNode(String id, Kind kind, String action, Map<String,String> inputs) {
        return new PlanNode(id, kind, null, null, null, inputs, action);
    }

    /** End node with its response mapping into upstream node outputs. */
    public static PlanNode endNode(String id, Map<String, String> inputsTemplate) {
        return new PlanNode(id, Kind.END, null, null, null, inputsTemplate);
    }

    static Map<String, Object> unmodifiable(Map<String, Object> value) {
        return java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(value));
    }
}
