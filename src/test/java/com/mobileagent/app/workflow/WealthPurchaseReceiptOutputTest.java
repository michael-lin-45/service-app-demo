package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.OverAllStateBuilder;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class WealthPurchaseReceiptOutputTest {

    @Test
    void confirmationDurationUsesTheActualStartFromTheSameAgentLifetime() {
        var clock = new io.micrometer.core.instrument.MockClock();
        var meter = new io.micrometer.core.instrument.simple.SimpleMeterRegistry(
                io.micrometer.core.instrument.simple.SimpleConfig.DEFAULT, clock);
        try {
            var hook = new WealthPurchaseGraphConfig.ConfirmationSkillMetrics(meter);
            var nextLifetime = new WealthPurchaseGraphConfig.ConfirmationSkillMetrics(meter);
            var event = hook.beforeAgent(new OverAllState(), null).join();
            clock.add(java.time.Duration.ofMillis(410));
            var state = new OverAllState(event);
            nextLifetime.afterAgent(state, null).join();
            assertThat(meter.find("ai.skill.execution.duration").timer()).isNull();
            var cleared = hook.afterAgent(state, null).join();
            hook.afterAgent(new OverAllState(cleared), null).join();
            var timer = meter.get("ai.skill.execution.duration").tag("skill_name", "fund_purchase_confirmation").timer();
            assertThat(timer.count()).isEqualTo(1);
            assertThat(timer.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS)).isEqualTo(410.0);
        } finally {
            meter.close();
        }
    }

    @Test
    void acceptedReceiptGoesThroughStreamingOutputAndBusinessResult() {
        Map<String, Object> result = WealthPurchaseGraphConfig.purchaseReceipt(
                "ACCEPTED", "稳利宝稳健版", "10000", "ORD-1", "尾号1234", "12.00", "0.0012");

        assertThat(result.get("_outputContent").toString()).contains("您的基金购买申请已受理");
        assertThat(result.get("_businessType")).isEqualTo("WEALTH_PURCHASE");
        assertThat(result.get("_businessResultCode")).isEqualTo("ACCEPTED");
        assertThat(result.get("streaming_output")).isNotNull();
    }

    @Test
    void englishReceiptUsesProjectedNames() {
        Map<String, Object> result = WealthPurchaseGraphConfig.purchaseReceipt(
                "ACCEPTED", "稳利宝稳健版", "10000", "ORD-1", "尾号****1234 储蓄卡", "0", "0", "en-US");
        String text = result.get("_outputContent").toString();
        assertThat(text).contains("Your fund purchase request has been accepted", "Steady Gain Balanced", "Debit card ****1234");
        assertThat(text).doesNotContain("稳利宝", "储蓄卡", "您的基金");
    }

    @Test
    void rejectsMismatchedDebitAccountAndSubmitsABoundPreviewOnlyOnce() {
        var graph = new WealthPurchaseGraphConfig(null, null, null, null, null, null, null);
        ScriptExecutor executor = mock(ScriptExecutor.class);
        ReflectionTestUtils.setField(graph, "scriptExecutor", executor);
        String script = "scripts/wealth/FUND_PURCHASE/fund_purchase.py";
        when(executor.execute(script, "--action", "submit", "--customer-id", "fixture-customer",
                "--confirmation-id", "PRV-1", "--auth-id", "AUTH-1", "--account-id", "demo-1",
                "--idempotency-key", "PRV-1"))
                .thenReturn(ScriptExecutor.ScriptResult.success(
                        Map.of("orderId", "ORD-1", "orderStatus", "ACCEPTED", "accountId", "demo-1"),
                        Map.of("fundPurchase.orderStatus", "ACCEPTED")));

        Map<String, Object> rejected = ReflectionTestUtils.invokeMethod(graph, "submitNode", purchaseState("demo-2"));
        assertThat(rejected).containsEntry("fundPurchase.rejectCode", "ORDER_SUBMIT_FAILED");
        verifyNoInteractions(executor);

        Map<String, Object> accepted = ReflectionTestUtils.invokeMethod(graph, "submitNode", purchaseState("demo-1"));
        Map<String, Object> replayed = ReflectionTestUtils.invokeMethod(graph, "submitNode", purchaseState("demo-1"));
        assertThat(accepted).containsEntry("fundPurchase.orderId", "ORD-1");
        assertThat(replayed).containsEntry("fundPurchase.rejectCode", "DUPLICATE_PREVIEW");
        verify(executor).execute(script, "--action", "submit", "--customer-id", "fixture-customer",
                "--confirmation-id", "PRV-1", "--auth-id", "AUTH-1", "--account-id", "demo-1",
                "--idempotency-key", "PRV-1");
    }

    @Test
    void preservesTheAutomaticallySelectedAccountInThePreview() {
        var graph = new WealthPurchaseGraphConfig(null, null, null, null, null, null, null);
        ScriptExecutor executor = mock(ScriptExecutor.class);
        ReflectionTestUtils.setField(graph, "scriptExecutor", executor);
        when(executor.execute("scripts/wealth/FUND_PURCHASE/fund_purchase.py", "--action", "assembly_build",
                "--customer-id", "fixture-customer", "--fund-code", "FUND-1", "--amount", "10000",
                "--account-id", "demo-1"))
                .thenReturn(ScriptExecutor.ScriptResult.success(
                        Map.of("passed", true, "mode", "transaction_enabled"),
                        Map.of("fundPurchase.debitAccount", "demo-1", "fundPurchase.previewRef", "PRV-1")));
        var state = OverAllStateBuilder.builder().withData(Map.of(
                "fundPurchase.customerId", "fixture-customer", "fundPurchase.fundCode", "FUND-1",
                "fundPurchase.amount", "10000", "fundPurchase.availableAccounts",
                "[{\"accountId\":\"demo-1\",\"label\":\"account\"}]")).build();

        Map<String, Object> preview = ReflectionTestUtils.invokeMethod(graph, "batchAssemblyNode", state);

        assertThat(preview).containsEntry("fundPurchase.accountId", "demo-1")
                .containsEntry("fundPurchase.debitAccount", "demo-1")
                .containsEntry("fundPurchase.previewRef", "PRV-1");
    }

    private static OverAllState purchaseState(String debitAccount) {
        Map<String, Object> data = Map.of(
                "fundPurchase.customerId", "fixture-customer", "fundPurchase.accountId", "demo-1",
                "fundPurchase.debitAccount", debitAccount, "fundPurchase.previewRef", "PRV-1",
                "fundPurchase.authId", "AUTH-1");
        Map<String, KeyStrategy> strategies = new HashMap<>();
        data.keySet().forEach(key -> strategies.put(key, new ReplaceStrategy()));
        return OverAllStateBuilder.builder().withKeyStrategies(strategies).withData(data).build();
    }

}
