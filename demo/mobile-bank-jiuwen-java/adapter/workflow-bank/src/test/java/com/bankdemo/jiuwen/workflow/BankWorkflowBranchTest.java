package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.example.bankintent.agent.BankTools;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class BankWorkflowBranchTest {
    @TempDir java.nio.file.Path temp;

    @AfterEach
    void clearAccountTruth() {
        AccountTestDatabase.clear();
    }
    record Execution(Object output, List<ObservedWorkflowNode.NodeEvidence> nodes, List<EdgeTransferRegistry.Claim> claims, int tools) { }
    private static Execution run(String planId, Map<String,Object> inputs) {
        var calls = new AtomicInteger();
        var compiler = new WorkflowPlanCompiler(name -> {
            Tool original = BankWorkflowTools.resolve(name);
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

    @Test void supportedAccountExecutesOnlyKnownBranchAndClaimsTheActualMergeEdge() throws Exception {
        var db = AccountTestDatabase.seed(temp, "31400.00");
        AccountTestDatabase.install(db);
        String expected = AccountTestDatabase.balance(db);
        var actual = run(BankWorkflowPlans.BALANCE, Map.of("account", "工资卡"));
        assertThat(actual.tools()).isEqualTo(1);
        assertThat(actual.nodes()).extracting(ObservedWorkflowNode.NodeEvidence::nodeId)
                .contains("validate_account", "choose_account", "query_balance", "format_balance")
                .doesNotContain("unsupported_account");
        assertThat(actual.claims()).allSatisfy(claim -> assertThat(claim.accepted()).isTrue());
        assertThat(actual.claims()).anyMatch(claim -> claim.from().equals("format_balance") && claim.to().equals("end"));
        // 金额认 DB 真源：取 provider 实际值，并挡住被作废的常量与已下线的总资产段。
        assertThat(String.valueOf(actual.output())).contains("可用余额").contains(expected)
                .doesNotContain("328650.00").doesNotContain("78650.00").doesNotContain("总资产");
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
        assertThat(String.valueOf(actual.output())).contains("R2", "3.5%").doesNotContain("R3", "3.6%");
        assertThat(actual.nodes().stream().map(ObservedWorkflowNode.NodeEvidence::runId).distinct()).hasSize(2);
        assertThat(actual.claims()).allSatisfy(claim -> assertThat(claim.accepted()).isTrue());
    }

    @Test void unsupportedRiskDoesNotExecuteAnyRecommendationOrChildWorkflow() {
        var actual = run(BankWorkflowPlans.WEALTH, Map.of("query", "产品", "risk", "R9"));
        assertThat(actual.tools()).isZero();
        assertThat(actual.nodes().stream().map(ObservedWorkflowNode.NodeEvidence::runId).distinct()).hasSize(1);
        assertThat(String.valueOf(actual.output())).contains("UNSUPPORTED_RISK").doesNotContain("annualRate");
    }

    @Test void productExplainUsesTheCatalogInsteadOfTheTwoToolSamples() {
        var actual = run(BankWorkflowPlans.PRODUCT, Map.of("query", "解读 稳利宝稳健版的收益", "product", "稳利宝稳健版"));
        assertThat(actual.tools()).isZero();
        assertThat(actual.nodes()).extracting(ObservedWorkflowNode.NodeEvidence::nodeId)
                .contains("validate_product", "select_product", "format_product")
                .doesNotContain("unsupported_product");
        String rendered = String.valueOf(actual.output());
        assertThat(rendered).contains("稳利宝稳健版", "WLB-WJ", "R2", "3.5%", "灵活申赎", "国债");
    }

    @Test void unknownProductNameRoutesToTheReadableFallback() {
        // 负向用例：活钱A ETF 不存在，预期无数据；缺陷判据是“真实存在的产品名命中不了”。
        var actual = run(BankWorkflowPlans.PRODUCT, Map.of("query", "解读 活钱A ETF的收益", "product", "活钱A ETF"));
        assertThat(actual.nodes()).extracting(ObservedWorkflowNode.NodeEvidence::nodeId)
                .contains("unsupported_product").doesNotContain("format_product");
        assertThat(String.valueOf(actual.output())).contains("PRODUCT_NOT_FOUND");
    }
}
