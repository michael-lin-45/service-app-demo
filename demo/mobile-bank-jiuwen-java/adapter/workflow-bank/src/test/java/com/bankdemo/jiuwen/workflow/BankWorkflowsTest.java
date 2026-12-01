/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.example.bankintent.agent.BankTools;
import com.openjiuwen.core.workflow.WorkflowOutput;
import java.util.Map;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Task 3 deterministic legs: the two registered graphs really call the unmodified
 * BankTools read-only tools; the wealth graph executes a real child workflow; unknown
 * intents are refused explicitly.
 */
class BankWorkflowsTest {

    @TempDir java.nio.file.Path temp;

    @AfterEach
    void clearAccountTruth() {
        AccountTestDatabase.clear();
    }

    /** 可用余额期望值取自临时真源库，不写字面量。 */
    private String seedAccountTruth() throws Exception {
        java.nio.file.Path db = AccountTestDatabase.seed(temp, "20500.00");
        AccountTestDatabase.install(db);
        return AccountTestDatabase.balance(db);
    }

    private static WorkflowBankHandler handler() {
        WorkflowPlanCompiler compiler = new WorkflowPlanCompiler(BankWorkflowTools::resolve, BankWorkflowPlans::require);
        return new WorkflowBankHandler(compiler, TestSessions::newSession);
    }

    @Test
    void balanceGraphExecutesTheRealBankToolAndCarriesItsActualOutput() throws Exception {
        String expected = seedAccountTruth();
        WorkflowBankHandler.Result result = handler().handle(BankWorkflowPlans.BALANCE,
                Map.of("account", "工资卡"));

        assertThat(result.planHash()).isEqualTo(
                WorkflowDefinitionExporter.planHash(BankWorkflowPlans.require(BankWorkflowPlans.BALANCE)));
        assertThat(result.runId()).startsWith("wfrun-");
        WorkflowOutput output = result.output();
        assertThat(output).isNotNull();
        String rendered = String.valueOf(output);
        // 账户与可用余额认 DB 真源：断言取 provider 实际值，并挡住常量回流（328650.00 / 78650.00）与已下线的总资产段。
        assertThat(rendered).contains("可用余额").contains(expected)
                .doesNotContain("328650.00").doesNotContain("78650.00")
                .doesNotContain("总资产").doesNotContain("持仓明细");
    }

    @Test
    void wealthGraphReportsWaitingSourceWhenNoSharedCatalogIsConfigured() {
        WorkflowBankHandler.Result result = handler().handle(BankWorkflowPlans.WEALTH,
                Map.of("query", "稳健理财推荐"));
        assertThat(result.output()).isNotNull();
        String rendered = String.valueOf(result.output());
        assertThat(rendered).contains("WAITING_SOURCE", "SHARED_PRODUCT_SOURCE_NOT_CONFIGURED")
                .doesNotContain("稳利宝稳健版");
    }

    @Test
    void productExplainWaitsWhenSharedCatalogSourceIsUnavailable() {
        WorkflowBankHandler.Result result = handler().handle(BankWorkflowPlans.PRODUCT,
                Map.of("query", "产品解读 稳利宝稳健版", "product", "稳利宝稳健版"));
        assertThat(result.output()).isNotNull();
        String rendered = String.valueOf(result.output());
        assertThat(rendered).contains("WAITING_SOURCE", "暂无可核验的产品资料来源")
                .doesNotContain("WLB-WJ");
    }

    @Test
    void defaultQuestionsAndTabQuestionsRouteToAnExecutablePlan() {
        assertThat(WorkflowBankChatController.route("查一下我的账户余额")).isEqualTo(BankWorkflowPlans.BALANCE);
        assertThat(WorkflowBankChatController.route("我的持仓情况怎么样")).isEqualTo(BankWorkflowPlans.BALANCE);
        assertThat(WorkflowBankChatController.route("查一下近3个月的收支明细")).isEqualTo(BankWorkflowPlans.BALANCE);
        assertThat(WorkflowBankChatController.route("分析一下我的资产配置")).isEqualTo(BankWorkflowPlans.BALANCE);
        assertThat(WorkflowBankChatController.route("我想转账")).isEqualTo(BankWorkflowPlans.TRANSFER);
        assertThat(WorkflowBankChatController.route("看看有什么理财产品")).isEqualTo(BankWorkflowPlans.WEALTH);
        assertThat(WorkflowBankChatController.route("评估一下我的投资风险")).isEqualTo(BankWorkflowPlans.WEALTH);
        assertThat(WorkflowBankChatController.route("解读 活钱A ETF的收益")).isEqualTo(BankWorkflowPlans.PRODUCT);
        assertThat(WorkflowBankChatController.extractProductName("解读 活钱A ETF的收益")).isEqualTo("活钱A ETF");
        assertThat(WorkflowBankChatController.extractProductName("产品解读 稳利宝稳健版")).isEqualTo("稳利宝稳健版");
    }

    @Test
    void incompleteTransferRequestsAskForDetailsBeforeCallingTheModel() {
        assertThat(WorkflowBankChatController.needsTransferDetails("I want to transfer money")).isTrue();
        assertThat(WorkflowBankChatController.needsTransferDetails("我要转账")).isTrue();
        assertThat(WorkflowBankChatController.needsTransferDetails("给张三转账100元")).isFalse();
        assertThat(WorkflowBankChatController.needsTransferDetails("转账给张三100元")).isFalse();
        assertThat(WorkflowBankChatController.needsTransferDetails("Transfer 500 to Mom")).isFalse();
        assertThat(WorkflowBankChatController.needsTransferDetails("Transfer 1.00 to Tom")).isFalse();
        assertThat(WorkflowBankChatController.needsTransferDetails("Transfer money to a friend")).isTrue();
        assertThat(WorkflowBankChatController.needsTransferDetails("转账0元给张三")).isTrue();
        assertThat(WorkflowBankChatController.needsTransferDetails("Transfer 1.001 to Tom")).isTrue();
        assertThat(WorkflowBankChatController.needsTransferDetails("推荐理财产品")).isFalse();
    }

    @Test
    void renderedTextMatchesTheFrontendAccountAndProductParsers() throws Exception {
        String expected = seedAccountTruth();
        String account = WorkflowBankChatController.render(
                handler().handle(BankWorkflowPlans.BALANCE, Map.of("account", "工资卡")));
        // 可用余额断言取 provider 实际值；总资产段已下线，且不得出现任何被作废的演示常量。
        assertThat(account).contains("可用余额：" + expected + "元")
                .doesNotContain("【DEMO】")
                .doesNotContain("总资产").doesNotContain("328650.00").doesNotContain("78650.00")
                .doesNotContain("持仓明细").doesNotContain("近3个月应收情况");

        String product = WorkflowBankChatController.render(handler().handle(BankWorkflowPlans.PRODUCT,
                Map.of("query", "产品解读 稳利宝稳健版", "product", "稳利宝稳健版")));
        assertThat(product).contains("暂无可核验的产品资料来源", "暂不提供产品解读")
                .doesNotContain("【DEMO】", "WLB-WJ");
    }

    @Test
    void productExplainIsNotEvaluableWhenSharedCatalogSourceIsUnavailable() {
        WorkflowBankHandler.Result result = handler().handle(BankWorkflowPlans.PRODUCT,
                Map.of("query", "解读 活钱A ETF的收益", "product", "活钱A ETF"));
        assertThat(result.output()).isNotNull();
        String rendered = String.valueOf(result.output());
        assertThat(rendered).contains("WAITING_SOURCE", "暂无可核验的产品资料来源")
                .doesNotContain("PRODUCT_NOT_FOUND", "WLB-WJ");
    }

    @Test
    void registryPlansAreImmutableAndExportedDefinitionsStayCanaryClean() {
        for (String planId : BankWorkflowPlans.registry().keySet()) {
            WorkflowPlan plan = BankWorkflowPlans.require(planId);
            String canonical = new String(WorkflowDefinitionExporter.canonicalBytes(plan),
                    java.nio.charset.StandardCharsets.UTF_8);
            // Field names in mappings are business structure; samples, model and
            // credential text must never appear.
            assertThat(canonical).doesNotContain("model").doesNotContain("prompt")
                    .doesNotContain("apiKey").doesNotContain("12800.5")
                    .doesNotContain("工资卡").doesNotContain("稳健理财推荐");
            assertThat(plan.nodes()).isNotEmpty();
        }
        // The wealth child is referenced, not duplicated as a second top-level plan id.
        assertThat(BankWorkflowPlans.require(BankWorkflowPlans.WEALTH).nodes()).anyMatch(
                node -> node.kind() == WorkflowPlan.Kind.SUB_WORKFLOW
                        && BankWorkflowPlans.WEALTH_CATALOG_CHILD.equals(node.childGraphId()));
    }

    @Test
    void unsupportedIntentIsRefusedExplicitlyNeverFallsBack() {
        assertThatThrownBy(() -> handler().handle("bank.transfer.v1", Map.of()))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessageContaining("PLAN_NOT_SUPPORTED");
    }

}
