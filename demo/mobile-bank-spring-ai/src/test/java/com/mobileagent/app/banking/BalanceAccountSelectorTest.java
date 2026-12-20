package com.mobileagent.app.banking;

import com.mobileagent.app.orchestration.StepResultSinkRegistry;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BalanceAccountSelectorTest {
    private static final String CURRENT = "查询我的账户余额";

    @Test
    void explicitSelectorCannotBeErasedByPlannerOrTool() {
        assertFalse(BalanceAccountSelector.rejectsOrchestratedBalance(CURRENT, CURRENT, CURRENT));
        assertTrue(BalanceAccountSelector.rejectsOrchestratedBalance(
                "做个理财规划，先查询ACC_OTHER_1234的账户余额", null, "查询ACC_OTHER_1234的余额"));
        assertTrue(BalanceAccountSelector.rejectsOrchestratedBalance(
                "做个理财规划，先查询尾号4321的账户余额", null, CURRENT));
        assertTrue(BalanceAccountSelector.rejectsOrchestratedBalance(CURRENT, "改查尾号4321的余额", CURRENT));
        assertTrue(BalanceAccountSelector.rejectsOrchestratedBalance(CURRENT, null, "查询尾号4321的余额"));
        assertTrue(BalanceAccountSelector.rejectsOrchestratedBalance(null, CURRENT, CURRENT));
    }

    @Test
    void onlySeparateBoundedTransferFieldCanOwnTheSelector() {
        assertFalse(BalanceAccountSelector.rejectsOrchestratedBalance(
                "查询我的账户余额，然后转账，备注写 balance ACC_OTHER_1234", null, CURRENT));
        assertFalse(BalanceAccountSelector.rejectsOrchestratedBalance(
                "查询我的账户余额；然后转给ACC_OTHER_1234", null, CURRENT));
        assertTrue(BalanceAccountSelector.rejectsOrchestratedBalance(
                "查询我的账户余额，参考ACC_OTHER_1234", null, CURRENT));
        assertTrue(BalanceAccountSelector.rejectsOrchestratedBalance(
                "查询我的账户余额，然后转账，备注写ACC_OTHER_1234，查尾号4321的余额", null, CURRENT));
    }

    @Test
    void anInvocationCannotUndoAnEarlierRefusalOrExecuteTwice() {
        var registry = new StepResultSinkRegistry();
        registry.register("thread-1");
        registry.register("thread-2");
        assertEquals(StepResultSinkRegistry.BalanceCall.REJECT, registry.claimBalanceCall("thread-1", "s-0", true));
        assertEquals(StepResultSinkRegistry.BalanceCall.REJECT, registry.claimBalanceCall("thread-1", "s-0", false));
        assertEquals(StepResultSinkRegistry.BalanceCall.ALLOW, registry.claimBalanceCall("thread-2", "s-0", false));
        assertEquals(StepResultSinkRegistry.BalanceCall.ALREADY_ALLOWED, registry.claimBalanceCall("thread-2", "s-0", true));
        registry.unregister("thread-1");
        assertEquals(StepResultSinkRegistry.BalanceCall.REJECT, registry.claimBalanceCall("thread-1", "s-0", false));
        registry.register("thread-1");
        assertEquals(StepResultSinkRegistry.BalanceCall.ALLOW, registry.claimBalanceCall("thread-1", "s-0", false));
    }

    @Test
    void rejectedBalanceDoesNotSatisfyDependencies() {
        var balance = new OrchestrationStep();
        balance.setStepId("s-0");
        balance.reject("turn-1");
        var dependent = new OrchestrationStep();
        dependent.setStepId("s-1");
        dependent.setStatus(StepStatus.PENDING);
        dependent.setDependsOnStepIds("s-0");
        List<Object> steps = List.of(balance, dependent);
        assertFalse(StepFinder.areDependenciesResolved("s-0", steps));
        assertFalse(StepFinder.areDependenciesResolved("s-1", steps));
        assertTrue(StepFinder.areDependenciesResolved(null, steps));
    }
}
