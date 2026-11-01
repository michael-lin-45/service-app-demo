/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.example.bankintent.agent.BankTools;
import com.openjiuwen.core.workflow.WorkflowOutput;
import java.util.Map;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Task 3 deterministic legs: the two registered graphs really call the unmodified
 * BankTools read-only tools; the wealth graph executes a real child workflow; unknown
 * intents are refused explicitly.
 */
class BankWorkflowsTest {

    private static WorkflowBankHandler handler() {
        WorkflowPlanCompiler compiler = new WorkflowPlanCompiler(
                toolName -> BankTools.BALANCE.equals(toolName) ? BankTools.balance()
                        : BankTools.WEALTH_RECOMMEND.equals(toolName) ? BankTools.wealthRecommendation()
                        : null,
                BankWorkflowPlans::require);
        return new WorkflowBankHandler(compiler, TestSessions::newSession);
    }

    @Test
    void balanceGraphExecutesTheRealBankToolAndCarriesItsActualOutput() {
        WorkflowBankHandler.Result result = handler().handle(BankWorkflowPlans.BALANCE,
                Map.of("account", "工资卡"));

        assertThat(result.planHash()).isEqualTo(
                WorkflowDefinitionExporter.planHash(BankWorkflowPlans.require(BankWorkflowPlans.BALANCE)));
        assertThat(result.runId()).startsWith("wfrun-");
        WorkflowOutput output = result.output();
        assertThat(output).isNotNull();
        String rendered = String.valueOf(output);
        // The real BankTools.balance values (upstream demo): status COMPLETED, 12800.5 CNY.
        assertThat(rendered).contains("12800.5").contains("CNY");
    }

    @Test
    void wealthGraphRunsTheToolAndTheRealChildWorkflow() {
        WorkflowBankHandler.Result result = handler().handle(BankWorkflowPlans.WEALTH,
                Map.of("query", "稳健理财推荐"));
        assertThat(result.output()).isNotNull();
        String rendered = String.valueOf(result.output());
        // The real BankTools.wealthRecommendation products (upstream demo).
        assertThat(rendered).contains("稳盈90天").contains("R2").contains("2.8%");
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
