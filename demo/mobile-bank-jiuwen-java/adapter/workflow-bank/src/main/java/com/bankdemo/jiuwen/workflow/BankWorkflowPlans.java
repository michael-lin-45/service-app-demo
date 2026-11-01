/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import java.util.Map;
import java.util.NoSuchElementException;

/**
 * The frozen plan registry of the read-only bank Workflow mode (Task 3).
 *
 * <p>Both business graphs are immutable and call only the registered read-only tools:
 * balance and wealth recommendation. The wealth graph routes through a real child
 * workflow (bank.wealth.catalog.v1) - the child never becomes a second top-level run.</p>
 */
public final class BankWorkflowPlans {

    /** Real read-only tool names bound to BankTools by the resolver. */
    public static final String BALANCE_TOOL = "query_balance";
    public static final String WEALTH_TOOL = "recommend_wealth";

    /** Registered plan ids. */
    public static final String BALANCE = "bank.balance.readonly.v1";
    public static final String WEALTH = "bank.wealth.recommend.v1";
    public static final String WEALTH_CATALOG_CHILD = "bank.wealth.catalog.v1";

    private static final WorkflowPlan BALANCE_PLAN = WorkflowPlan.builder()
            .graphId(BALANCE)
            .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START)
                    .withInputs(Map.of("account", "${account}")))
            .node(WorkflowPlan.actionNode("validate_account", WorkflowPlan.Kind.TRANSFORM, "validate_account", Map.of("account", "${start.account}")))
            .node(WorkflowPlan.actionNode("choose_account", WorkflowPlan.Kind.ROUTER, "identity", Map.of("account", "${validate_account.account}", "classification", "${validate_account.classification}")))
            .node(WorkflowPlan.toolNode("query_balance", BALANCE_TOOL).withInputs(Map.of("account", "${choose_account.account}")))
            .node(WorkflowPlan.actionNode("format_balance", WorkflowPlan.Kind.TRANSFORM, "identity", Map.of("result", "${query_balance}")))
            .node(WorkflowPlan.actionNode("unsupported_account", WorkflowPlan.Kind.TRANSFORM, "unsupported_account", Map.of()))
            .node(WorkflowPlan.endNode("end", Map.of("result", "${format_balance.result}", "unsupported", "${unsupported_account}")))
            .edge("start", "validate_account").edge("validate_account", "choose_account")
            .route("choose_account", "choose_account.classification", Map.of("KNOWN", "query_balance"), "unsupported_account")
            .edge("query_balance", "format_balance").edge("format_balance", "end").edge("unsupported_account", "end")
            .build();

    private static final WorkflowPlan WEALTH_CATALOG_PLAN = WorkflowPlan.builder()
            .graphId(WEALTH_CATALOG_CHILD)
            // The sub component unwraps its private inputs envelope before invoking
            // the child. The child Start therefore resolves the root field directly.
            .node(WorkflowPlan.node("catalog-start", WorkflowPlan.Kind.START)
                    .withInputs(Map.of("query", "${query}")))
            .node(WorkflowPlan.toolNode("recommend_wealth_tool", WEALTH_TOOL).withInputs(Map.of("query", "${catalog-start.query}")))
            .node(WorkflowPlan.actionNode("normalize_products", WorkflowPlan.Kind.TRANSFORM, "normalize_products", Map.of("raw", "${recommend_wealth_tool}")))
            .node(WorkflowPlan.endNode("catalog-end", Map.of("result", "${normalize_products}")))
            .edge("catalog-start", "recommend_wealth_tool").edge("recommend_wealth_tool", "normalize_products").edge("normalize_products", "catalog-end")
            .build();

    private static final WorkflowPlan WEALTH_PLAN = WorkflowPlan.builder()
            .graphId(WEALTH)
            .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START)
                    .withInputs(Map.of("query", "${query}", "risk", "${risk}")))
            .node(WorkflowPlan.actionNode("validate_risk", WorkflowPlan.Kind.ROUTER, "validate_risk", Map.of("risk", "${start.risk}")))
            .node(WorkflowPlan.subWorkflowNode("recommend_catalog", WEALTH_CATALOG_CHILD).withInputs(Map.of("query", "${start.query}")))
            .node(WorkflowPlan.actionNode("filter_risk", WorkflowPlan.Kind.TRANSFORM, "filter_risk", Map.of("catalog", "${recommend_catalog}", "risk", "${validate_risk.risk}")))
            .node(WorkflowPlan.actionNode("format_products", WorkflowPlan.Kind.TRANSFORM, "format_products", Map.of("filtered", "${filter_risk}")))
            .node(WorkflowPlan.actionNode("unsupported_risk", WorkflowPlan.Kind.TRANSFORM, "unsupported_risk", Map.of()))
            .node(WorkflowPlan.endNode("end", Map.of("result", "${format_products}", "unsupported", "${unsupported_risk}")))
            .edge("start", "validate_risk")
            .route("validate_risk", "validate_risk.classification", Map.of("SUPPORTED", "recommend_catalog"), "unsupported_risk")
            .edge("recommend_catalog", "filter_risk").edge("filter_risk", "format_products")
            .edge("format_products", "end").edge("unsupported_risk", "end")
            .build();

    private static final Map<String, WorkflowPlan> REGISTRY = Map.of(
            BALANCE, BALANCE_PLAN,
            WEALTH, WEALTH_PLAN,
            WEALTH_CATALOG_CHILD, WEALTH_CATALOG_PLAN);

    private BankWorkflowPlans() { }

    /** @return the immutable registered plan for the id */
    public static WorkflowPlan require(String planId) {
        WorkflowPlan plan = REGISTRY.get(planId);
        if (plan == null) {
            throw new NoSuchElementException("PLAN_NOT_SUPPORTED: " + planId);
        }
        return plan;
    }

    static Map<String, WorkflowPlan> registry() {
        return REGISTRY;
    }
}
