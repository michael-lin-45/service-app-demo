package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.example.bankintent.agent.BankTools;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class BankWorkflowBranchTest {
    record Execution(Object output, List<ObservedWorkflowNode.NodeEvidence> nodes, List<EdgeTransferRegistry.Claim> claims, int tools) { }
    private static Execution run(String planId, Map<String,Object> inputs) {
        var calls = new AtomicInteger();
        var compiler = new WorkflowPlanCompiler(name -> {
            Tool original = BankTools.BALANCE.equals(name) ? BankTools.balance() : BankTools.wealthRecommendation();
            return new LocalFunction(original.getCard(), args -> {
                calls.incrementAndGet();
                try { return original.invoke(args); } catch (Exception failure) { throw new IllegalStateException(failure); }
            });
        }, BankWorkflowPlans::require);
        var nodes = new ArrayList<ObservedWorkflowNode.NodeEvidence>();
        var claims = new ArrayList<EdgeTransferRegistry.Claim>();
        var compiled = compiler.compileObserved(BankWorkflowPlans.require(planId), WorkflowRunScope.minimal("branch-" + UUID.randomUUID()),
                new EdgeTransferRegistry(), nodes, claims, WorkflowBankSessions.newSession());
        var output = compiled.execute(inputs, compiled.planHash());
        assertThat(output.getState()).isEqualTo(com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED);
        return new Execution(output.getResult(), nodes, claims, calls.get());
    }

    @Test void supportedAccountExecutesOnlyKnownBranchAndClaimsTheActualMergeEdge() {
        var actual = run(BankWorkflowPlans.BALANCE, Map.of("account", "工资卡"));
        assertThat(actual.tools()).isEqualTo(1);
        assertThat(actual.nodes()).extracting(ObservedWorkflowNode.NodeEvidence::nodeId)
                .contains("validate_account", "choose_account", "query_balance", "format_balance")
                .doesNotContain("unsupported_account");
        assertThat(actual.claims()).allSatisfy(claim -> assertThat(claim.accepted()).isTrue());
        assertThat(actual.claims()).anyMatch(claim -> claim.from().equals("format_balance") && claim.to().equals("end"));
        assertThat(String.valueOf(actual.output())).contains("12800.5");
    }

    @Test void unsupportedAccountDoesNotCallTheBalanceTool() {
        var actual = run(BankWorkflowPlans.BALANCE, Map.of("account", "未登记账户"));
        assertThat(actual.tools()).isZero();
        assertThat(actual.nodes()).extracting(ObservedWorkflowNode.NodeEvidence::nodeId)
                .contains("unsupported_account").doesNotContain("query_balance", "format_balance");
        assertThat(String.valueOf(actual.output())).contains("UNSUPPORTED_ACCOUNT").doesNotContain("12800.5");
        assertThat(actual.claims()).allSatisfy(claim -> assertThat(claim.accepted()).isTrue());
    }

    @Test void defaultLowRiskFiltersActualChildToolProductsInsteadOfOnlyChangingTheLabel() {
        var actual = run(BankWorkflowPlans.WEALTH, Map.of("query", "低风险推荐"));
        assertThat(actual.tools()).isEqualTo(1);
        assertThat(actual.nodes()).extracting(ObservedWorkflowNode.NodeEvidence::nodeId)
                .contains("validate_risk", "filter_risk", "normalize_products");
        assertThat(String.valueOf(actual.output())).contains("R2", "2.8%").doesNotContain("R3", "3.6%");
        assertThat(actual.nodes().stream().map(ObservedWorkflowNode.NodeEvidence::runId).distinct()).hasSize(2);
        assertThat(actual.claims()).allSatisfy(claim -> assertThat(claim.accepted()).isTrue());
    }

    @Test void unsupportedRiskDoesNotExecuteAnyRecommendationOrChildWorkflow() {
        var actual = run(BankWorkflowPlans.WEALTH, Map.of("query", "产品", "risk", "R9"));
        assertThat(actual.tools()).isZero();
        assertThat(actual.nodes().stream().map(ObservedWorkflowNode.NodeEvidence::runId).distinct()).hasSize(1);
        assertThat(String.valueOf(actual.output())).contains("UNSUPPORTED_RISK").doesNotContain("annualRate");
    }
}
