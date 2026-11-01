/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Canonical definition export from the very same immutable {@link WorkflowPlan} that
 * compiles the executed Core Workflow (Task 2, WF-01).
 *
 * <p>Object keys are sorted (canonical), arrays keep the plan's own order. The hash
 * covers exactly these canonical bytes and contains no run identity. Only business
 * structure is exported - never model names, prompts, credentials or account samples.</p>
 */
public final class WorkflowDefinitionExporter {

    private static final ObjectMapper CANONICAL = new ObjectMapper();

    private WorkflowDefinitionExporter() { }

    /** @return canonical definition map of the plan */
    public static Map<String, Object> canonicalDefinition(WorkflowPlan plan) {
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (WorkflowPlan.PlanNode node : plan.nodes()) {
            Map<String, Object> row = new HashMap<>();
            if (node.childGraphId() != null) row.put("childGraphId", node.childGraphId());
            if (node.description() != null) row.put("description", node.description());
            if (node.inputsTemplate() != null) row.put("inputsTemplate", node.inputsTemplate());
            row.put("id", node.id());
            row.put("kind", node.kind().name());
            if (node.toolName() != null) row.put("toolName", node.toolName());
            if (node.action() != null) row.put("action", node.action());
            nodes.add(row);
        }
        List<Map<String, Object>> edges = new ArrayList<>();
        for (WorkflowPlan.PlanEdge edge : plan.edges()) {
            Map<String, Object> row = new HashMap<>();
            row.put("from", edge.from());
            row.put("to", edge.to());
            edges.add(row);
        }
        Map<String, Object> value = new HashMap<>();
        value.put("schema_version", "1");
        if (plan.sampleOrigin() != null) value.put("sample_origin", plan.sampleOrigin());
        value.put("graph_id", plan.graphId());
        value.put("revision", plan.revision());
        value.put("version", plan.version());
        value.put("nodes", nodes);
        value.put("edges", edges);
        if (!plan.routes().isEmpty()) {
            value.put("routes", plan.routes().stream().map(route -> Map.of("from", route.from(),
                    "statePath", route.statePath(), "cases", route.cases(), "defaultTarget", route.defaultTarget())).toList());
        }
        return value;
    }

    /** @return canonical JSON bytes (sorted object keys, plan-ordered arrays) */
    public static byte[] canonicalBytes(WorkflowPlan plan) {
        try {
            return CANONICAL.writeValueAsBytes(sortedDeep(canonicalDefinition(plan)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** @return SHA-256 hex of the canonical bytes; excludes any run identity */
    public static String planHash(WorkflowPlan plan) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonicalBytes(plan)));
        } catch (java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static Object sortedDeep(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((key, nested) -> sorted.put(String.valueOf(key), sortedDeep(nested)));
            return sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> ordered = new ArrayList<>();
            list.forEach(item -> ordered.add(sortedDeep(item)));
            return ordered;
        }
        return value;
    }
}
