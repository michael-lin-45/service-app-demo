/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.example.bankintent.agent.BankTools;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WF-07/08/09/15 deterministic legs (Task 4): the private transfer token really flows
 * through the Core data mapping, claims are one-time and exact, forged/replayed/
 * cross-run tokens stay unknown, the token never reaches the exported result, and
 * parallel runs stay isolated.
 */
class WorkflowExecutionEvidenceTest {

    @TempDir java.nio.file.Path temp;

    @AfterEach
    void clearAccountTruth() {
        AccountTestDatabase.clear();
    }

    private static WorkflowPlanCompiler observedCompiler() {
        return new WorkflowPlanCompiler(BankWorkflowTools::resolve, BankWorkflowPlans::require);
    }

    @Test
    void transferTokenFlowsThroughRealMappingAndClaimsExactlyOncePerEdge() throws Exception {
        var db = AccountTestDatabase.seed(temp, "20500.00");
        AccountTestDatabase.install(db);
        String expected = AccountTestDatabase.balance(db);
        WorkflowPlanCompiler compiler = observedCompiler();
        WorkflowRunScope scope = WorkflowRunScope.minimal("evt-run-1");
        EdgeTransferRegistry registry = new EdgeTransferRegistry();
        List<ObservedWorkflowNode.NodeEvidence> evidence = new ArrayList<>();
        List<EdgeTransferRegistry.Claim> claims = new ArrayList<>();

        var compiled = compiler.compileObserved(BankWorkflowPlans.require(BankWorkflowPlans.BALANCE),
                scope, registry, evidence, claims, TestSessions.newSession());
        WorkflowOutput output = compiled.execute(Map.of("account", "工资卡"), compiled.planHash());

        // Every edge claimed exactly once, in execution order start -> tool -> end.
        assertThat(claims).extracting(EdgeTransferRegistry.Claim::accepted).containsExactly(true, true, true, true, true);
        assertThat(claims).extracting(EdgeTransferRegistry.Claim::from).containsExactly("start", "validate_account", "choose_account", "query_balance", "format_balance");
        assertThat(claims).extracting(EdgeTransferRegistry.Claim::to).containsExactly("validate_account", "choose_account", "query_balance", "format_balance", "end");
        assertThat(claims).extracting(EdgeTransferRegistry.Claim::reason).containsOnlyNulls();
        assertThat(evidence).hasSize(6).allSatisfy(row -> assertThat(row.success()).isTrue());
        assertThat(registry.unknowns(scope.runId())).isEmpty();
        assertThat(registry.outstanding(scope.runId())).isEmpty();
        // Business value survived the observed wrapping; the token did not. 金额取 DB 真源实际值。
        assertThat(String.valueOf(output.getResult())).contains("可用余额").contains(expected)
                .doesNotContain("328650.00").doesNotContain("总资产");
        assertThat(String.valueOf(output.getResult())).doesNotContain(EdgeTransferRegistry.TOKEN_KEY_PREFIX);
    }

    @Test
    void forgedReplayedAndCrossRunTokensStayUnknownNotFabricated() {
        EdgeTransferRegistry registry = new EdgeTransferRegistry();
        String token = registry.issue("run-a", "start", "tool");

        assertThat(registry.claim("run-a", "start", "tool", "deadbeef").reason())
                .isEqualTo("TOKEN_FORGED_OR_REPLAYED");
        assertThat(registry.claim("run-a", "start", "tool", null).reason()).isEqualTo("TOKEN_MISSING");
        assertThat(registry.claim("run-b", "start", "tool", token).reason()).isEqualTo("RUN_UNKNOWN");
        assertThat(registry.claim("run-a", "other", "tool", token).reason()).isEqualTo("EDGE_MISMATCH");
        assertThat(registry.claim("run-a", "start", "other", token).reason()).isEqualTo("EDGE_MISMATCH");
        assertThat(registry.claim("run-a", "start", "tool", token).accepted()).isTrue();
        assertThat(registry.claim("run-a", "start", "tool", token).reason()).isEqualTo("TOKEN_REPLAYED");

        assertThat(registry.unknowns("run-a")).hasSize(5);
        // A claim against an unknown run has no state to record into; the returned
        // reason above is the evidence surface for that case.
        assertThat(registry.unknowns("run-b")).isEmpty();
    }

    @Test
    void concurrentClaimsElectExactlyOneWinner() throws Exception {
        EdgeTransferRegistry registry = new EdgeTransferRegistry();
        String token = registry.issue("run-c", "start", "tool");
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger accepted = new AtomicInteger();
        List<EdgeTransferRegistry.Claim> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                ready.countDown();
                try {
                    go.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                EdgeTransferRegistry.Claim claim = registry.claim("run-c", "start", "tool", token);
                if (claim.accepted()) {
                    accepted.incrementAndGet();
                }
                synchronized (results) {
                    results.add(claim);
                }
            });
        }
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        assertThat(accepted.get()).isEqualTo(1);
        assertThat(results).hasSize(threads);
    }

    @Test
    void releaseAfterRunLeavesNoClaimableTokens() {
        EdgeTransferRegistry registry = new EdgeTransferRegistry();
        String token = registry.issue("run-d", "start", "tool");
        registry.release("run-d");
        assertThat(registry.claim("run-d", "start", "tool", token).reason()).isEqualTo("RUN_UNKNOWN");
        assertThat(registry.outstanding("run-d")).isEmpty();
    }

    @Test
    void scopeChildKeepsParentageAndNeverBecomesATopLevelRun() {
        WorkflowRunScope parent = WorkflowRunScope.minimal("evt-run-parent");
        WorkflowRunScope child = parent.child("evt-run-child");
        assertThat(child.parentRunId()).isEqualTo("evt-run-parent");
        assertThat(child.systemKey()).isEqualTo(parent.systemKey());
        assertThat(child.producer()).isEqualTo(parent.producer());
        assertThat(child.sessionId()).isEqualTo(parent.sessionId());
        assertThat(child.inputTurnId()).isEqualTo(parent.inputTurnId());
        assertThat(child.runId()).isNotEqualTo(parent.runId());
    }
}
