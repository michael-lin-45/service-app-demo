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

    /** Real upstream tool names bound to BankTools by the resolver. */
    public static final String BALANCE_TOOL = "query_balance";
    public static final String WEALTH_TOOL = "recommend_wealth";
    /** 上游确定性演示转账（成功流水 TR-DEMO-0001），仅用于模拟转账场景。 */
    public static final String TRANSFER_TOOL = "execute_transfer";
    /** 上游确定性演示理财购买；订单号由幂等键派生，无幂等键时仍是 WP-DEMO-0001（仅模拟购买场景）。 */
    public static final String PURCHASE_TOOL = "purchase_wealth";

    /** Registered plan ids. */
    public static final String BALANCE = "bank.balance.readonly.v1";
    public static final String WEALTH = "bank.wealth.recommend.v1";
    public static final String WEALTH_CATALOG_CHILD = "bank.wealth.catalog.v1";
    /** 产品解读复用上游推荐工具的真实结果，再按名称选取并格式化。 */
    public static final String PRODUCT = "bank.product.explain.v1";
    /** 模拟转账：上游确定成功转账工具，仅 DEMO 语义。 */
    public static final String TRANSFER = "bank.transfer.demo.v1";
    /** 模拟理财购买：账户追问 → 复述确认 → 提交，订单号来自上游演示工具。 */
    public static final String PURCHASE = "bank.wealth.purchase.v1";
    /** 产品对比：与 Spring AI 侧 WEALTH_PORTFOLIO_COMPARE 同形的六维对比。 */
    public static final String COMPARE = "bank.wealth.compare.v1";

    private static final WorkflowPlan BALANCE_PLAN = WorkflowPlan.builder()
            .graphId(BALANCE)
            .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START)
                    .withInputs(Map.of("account", "${account}")))
            .node(WorkflowPlan.actionNode("validate_account", WorkflowPlan.Kind.TRANSFORM, "validate_account", Map.of("account", "${start.account}")))
            .node(WorkflowPlan.actionNode("choose_account", WorkflowPlan.Kind.ROUTER, "identity", Map.of("account", "${validate_account.account}", "classification", "${validate_account.classification}")))
            .node(WorkflowPlan.toolNode("query_balance", BALANCE_TOOL).withInputs(Map.of("account", "${choose_account.account}")))
            .node(WorkflowPlan.actionNode("format_balance", WorkflowPlan.Kind.TRANSFORM, "format_balance", Map.of("result", "${query_balance}")))
            .node(WorkflowPlan.actionNode("unsupported_account", WorkflowPlan.Kind.TRANSFORM, "unsupported_account", Map.of()))
            .node(WorkflowPlan.endNode("end", Map.of("result", "${format_balance}", "unsupported", "${unsupported_account}")))
            .edge("start", "validate_account").edge("validate_account", "choose_account")
            .route("choose_account", "choose_account.classification", Map.of("KNOWN", "query_balance"), "unsupported_account")
            .edge("query_balance", "format_balance").edge("format_balance", "end").edge("unsupported_account", "end")
            .build();

    private static final WorkflowPlan WEALTH_CATALOG_PLAN = WorkflowPlan.builder()
            .graphId(WEALTH_CATALOG_CHILD)
            // The sub component unwraps its private inputs envelope before invoking
            // the child. The child Start therefore resolves the root field directly.
            .node(WorkflowPlan.node("catalog-start", WorkflowPlan.Kind.START)
                    .withInputs(Map.of("query", "${query}", "risk", "${risk}",
                            "productType", "${productType}", "focusArea", "${focusArea}")))
            .node(WorkflowPlan.toolNode("recommend_wealth_tool", WEALTH_TOOL)
                    .withInputs(Map.of("query", "${catalog-start.query}", "risk", "${catalog-start.risk}",
                            "productType", "${catalog-start.productType}", "focusArea", "${catalog-start.focusArea}")))
            .node(WorkflowPlan.actionNode("normalize_products", WorkflowPlan.Kind.TRANSFORM, "normalize_products", Map.of("raw", "${recommend_wealth_tool}")))
            .node(WorkflowPlan.endNode("catalog-end", Map.of("result", "${normalize_products}")))
            .edge("catalog-start", "recommend_wealth_tool").edge("recommend_wealth_tool", "normalize_products").edge("normalize_products", "catalog-end")
            .build();

    private static final WorkflowPlan WEALTH_PLAN = WorkflowPlan.builder()
            .graphId(WEALTH)
            .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START)
                    .withInputs(Map.of("query", "${query}", "risk", "${risk}",
                            "productType", "${productType}", "focusArea", "${focusArea}")))
            .node(WorkflowPlan.actionNode("validate_risk", WorkflowPlan.Kind.ROUTER, "validate_risk", Map.of("risk", "${start.risk}")))
            .node(WorkflowPlan.subWorkflowNode("recommend_catalog", WEALTH_CATALOG_CHILD)
                    .withInputs(Map.of("query", "${start.query}", "risk", "${start.risk}",
                            "productType", "${start.productType}", "focusArea", "${start.focusArea}")))
            .node(WorkflowPlan.actionNode("filter_risk", WorkflowPlan.Kind.TRANSFORM, "filter_risk", Map.of("catalog", "${recommend_catalog}", "risk", "${validate_risk.risk}")))
            .node(WorkflowPlan.actionNode("format_products", WorkflowPlan.Kind.TRANSFORM, "format_products", Map.of("filtered", "${filter_risk}")))
            .node(WorkflowPlan.actionNode("unsupported_risk", WorkflowPlan.Kind.TRANSFORM, "unsupported_risk", Map.of()))
            .node(WorkflowPlan.endNode("end", Map.of("result", "${format_products}", "unsupported", "${unsupported_risk}")))
            .edge("start", "validate_risk")
            .route("validate_risk", "validate_risk.classification", Map.of("SUPPORTED", "recommend_catalog"), "unsupported_risk")
            .edge("recommend_catalog", "filter_risk").edge("filter_risk", "format_products")
            .edge("format_products", "end").edge("unsupported_risk", "end")
            .build();

    private static final WorkflowPlan PRODUCT_PLAN = WorkflowPlan.builder()
            .graphId(PRODUCT)
            .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START)
                    .withInputs(Map.of("query", "${query}", "product", "${product}")))
            .node(WorkflowPlan.actionNode("validate_product", WorkflowPlan.Kind.TRANSFORM, "validate_product",
                    Map.of("product", "${start.product}")))
            .node(WorkflowPlan.actionNode("select_product", WorkflowPlan.Kind.ROUTER, "select_product",
                    Map.of("product", "${validate_product.product}", "query", "${start.query}")))
            .node(WorkflowPlan.actionNode("format_product", WorkflowPlan.Kind.TRANSFORM, "format_product",
                    Map.of("selected", "${select_product}")))
            .node(WorkflowPlan.actionNode("unsupported_product", WorkflowPlan.Kind.TRANSFORM, "unsupported_product", Map.of()))
            .node(WorkflowPlan.endNode("end", Map.of("result", "${format_product}", "unsupported", "${unsupported_product}")))
            .edge("start", "validate_product").edge("validate_product", "select_product")
            .route("select_product", "select_product.classification", Map.of("READY", "format_product"), "unsupported_product")
            .edge("format_product", "end").edge("unsupported_product", "end")
            .build();

    private static final WorkflowPlan TRANSFER_PLAN = WorkflowPlan.builder()
            .graphId(TRANSFER)
            .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START)
                    .withInputs(Map.of("recipient", "${recipient}", "amount", "${amount}")))
            .node(WorkflowPlan.actionNode("validate_transfer", WorkflowPlan.Kind.ROUTER, "validate_transfer",
                    Map.of("recipient", "${start.recipient}", "amount", "${start.amount}")))
            .node(WorkflowPlan.toolNode("execute_transfer", TRANSFER_TOOL)
                    .withInputs(Map.of("recipient", "${validate_transfer.recipient}",
                            "amount", "${validate_transfer.amount}")))
            .node(WorkflowPlan.actionNode("format_transfer", WorkflowPlan.Kind.TRANSFORM, "format_transfer",
                    Map.of("result", "${execute_transfer}")))
            .node(WorkflowPlan.actionNode("unsupported_transfer", WorkflowPlan.Kind.TRANSFORM, "unsupported_transfer", Map.of()))
            .node(WorkflowPlan.endNode("end", Map.of("result", "${format_transfer}", "unsupported", "${unsupported_transfer}")))
            .edge("start", "validate_transfer")
            .route("validate_transfer", "validate_transfer.classification", Map.of("SUPPORTED", "execute_transfer"), "unsupported_transfer")
            .edge("execute_transfer", "format_transfer").edge("format_transfer", "end").edge("unsupported_transfer", "end")
            .build();

    private static final WorkflowPlan PURCHASE_PLAN = WorkflowPlan.builder()
            .graphId(PURCHASE)
            .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START)
                    .withInputs(Map.of("stage", "${stage}", "product", "${product}", "amount", "${amount}",
                            "accountLabel", "${accountLabel}", "idempotencyKey", "${idempotencyKey}",
                            "accountQuestion", "${accountQuestion}")))
            .node(WorkflowPlan.actionNode("classify_purchase", WorkflowPlan.Kind.ROUTER, "classify_purchase",
                    Map.of("stage", "${start.stage}")))
            .node(WorkflowPlan.actionNode("ask_account", WorkflowPlan.Kind.TRANSFORM, "ask_account_question",
                    Map.of("accountQuestion", "${start.accountQuestion}")))
            .node(WorkflowPlan.actionNode("ask_confirm", WorkflowPlan.Kind.TRANSFORM, "purchase_confirm_question",
                    Map.of("product", "${start.product}", "amount", "${start.amount}",
                            "accountLabel", "${start.accountLabel}")))
            .node(WorkflowPlan.actionNode("validate_purchase", WorkflowPlan.Kind.TRANSFORM, "validate_purchase",
                    Map.of("product", "${start.product}", "amount", "${start.amount}",
                            "account", "${start.accountLabel}", "idempotencyKey", "${start.idempotencyKey}")))
            .node(WorkflowPlan.toolNode("purchase_wealth", PURCHASE_TOOL)
                    .withInputs(Map.of("product", "${validate_purchase.product}",
                            "amount", "${validate_purchase.amount}",
                            // 账户与幂等键是真正的执行参数，不再只拼进回执文本。
                            "account", "${validate_purchase.account}",
                            "idempotencyKey", "${validate_purchase.idempotencyKey}")))
            .node(WorkflowPlan.actionNode("format_purchase", WorkflowPlan.Kind.TRANSFORM, "format_purchase",
                    Map.of("result", "${purchase_wealth}", "product", "${start.product}",
                            "amount", "${start.amount}", "accountLabel", "${start.accountLabel}")))
            .node(WorkflowPlan.actionNode("unsupported_purchase", WorkflowPlan.Kind.TRANSFORM,
                    "unsupported_purchase", Map.of()))
            .node(WorkflowPlan.endNode("end", Map.of("ask_account", "${ask_account}", "ask_confirm", "${ask_confirm}",
                    "result", "${format_purchase}", "unsupported", "${unsupported_purchase}")))
            .edge("start", "classify_purchase")
            .route("classify_purchase", "classify_purchase.classification",
                    Map.of("ASK_ACCOUNT", "ask_account", "CONFIRM", "ask_confirm", "SUBMIT", "validate_purchase"),
                    "unsupported_purchase")
            .edge("ask_account", "end").edge("ask_confirm", "end")
            .edge("validate_purchase", "purchase_wealth")
            .edge("purchase_wealth", "format_purchase").edge("format_purchase", "end")
            .edge("unsupported_purchase", "end")
            .build();

    private static final WorkflowPlan COMPARE_PLAN = WorkflowPlan.builder()
            .graphId(COMPARE)
            .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START)
                    .withInputs(Map.of("product1", "${product1}", "product2", "${product2}")))
            .node(WorkflowPlan.actionNode("format_compare", WorkflowPlan.Kind.TRANSFORM, "format_compare",
                    Map.of("product1", "${start.product1}", "product2", "${start.product2}")))
            .node(WorkflowPlan.endNode("end", Map.of("result", "${format_compare}")))
            .edge("start", "format_compare").edge("format_compare", "end")
            .build();

    private static final Map<String, WorkflowPlan> REGISTRY = Map.of(
            BALANCE, BALANCE_PLAN,
            WEALTH, WEALTH_PLAN,
            WEALTH_CATALOG_CHILD, WEALTH_CATALOG_PLAN,
            PRODUCT, PRODUCT_PLAN,
            TRANSFER, TRANSFER_PLAN,
            PURCHASE, PURCHASE_PLAN,
            COMPARE, COMPARE_PLAN);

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
