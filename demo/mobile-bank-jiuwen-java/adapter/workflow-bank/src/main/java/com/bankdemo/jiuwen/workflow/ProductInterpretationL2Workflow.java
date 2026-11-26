package com.bankdemo.jiuwen.workflow;

import java.util.Map;

/** Product-only Core Workflow. Global intent selection belongs to L0/L1. */
final class ProductInterpretationL2Workflow {
    private static final WorkflowPlan PLAN = WorkflowPlan.builder()
            .graphId(BankWorkflowPlans.PRODUCT).version("2.0.0")
            .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START)
                    .withInputs(Map.of("query", "${query}", "product", "${product}")))
            .node(WorkflowPlan.actionNode("extractParams", WorkflowPlan.Kind.TRANSFORM, "extract_product_params",
                    Map.of("query", "${start.query}", "product", "${start.product}")))
            .node(WorkflowPlan.actionNode("paramRouter", WorkflowPlan.Kind.ROUTER, "validate_product",
                    Map.of("product", "${extractParams.product}")))
            .node(WorkflowPlan.actionNode("askProductName", WorkflowPlan.Kind.TRANSFORM, "ask_product_name", Map.of()))
            .node(WorkflowPlan.actionNode("select_product", WorkflowPlan.Kind.TRANSFORM, "select_product",
                    Map.of("product", "${extractParams.product}", "query", "${start.query}")))
            .node(WorkflowPlan.actionNode("interpret_product", WorkflowPlan.Kind.TRANSFORM, "interpret_product",
                    Map.of("selected", "${select_product}", "query", "${start.query}")))
            .node(WorkflowPlan.actionNode("format_product", WorkflowPlan.Kind.TRANSFORM, "format_product",
                    Map.of("selected", "${interpret_product}")))
            .node(WorkflowPlan.endNode("end", Map.of("result", "${format_product}", "question", "${askProductName}")))
            .edge("start", "extractParams").edge("extractParams", "paramRouter")
            .route("paramRouter", "paramRouter.classification", Map.of("SUPPORTED", "select_product"), "askProductName")
            .edge("select_product", "interpret_product").edge("interpret_product", "format_product")
            .edge("format_product", "end").edge("askProductName", "end").build();

    static WorkflowPlan plan() { return PLAN; }
    static String question(Object value) {
        if (value instanceof Map<?, ?> map) {
            if (map.get("question") instanceof String text && !text.isBlank()) return text;
            for (Object child : map.values()) { String found = question(child); if (found != null) return found; }
        }
        return null;
    }
}
