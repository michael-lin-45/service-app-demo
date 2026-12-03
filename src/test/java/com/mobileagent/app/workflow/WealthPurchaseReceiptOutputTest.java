package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.OverAllStateBuilder;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.mobileagent.app.observability.SkillInvocationTrace;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.context.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class WealthPurchaseReceiptOutputTest {

    @Test
    void embeddedStreamErrorDiscardsEarlySuccessAndRepeatedFailureOnlyCountsOnce() {
        var meters = new SimpleMeterRegistry();
        try {
            var trace = new SkillInvocationTrace(Context.root());
            var config = RunnableConfig.builder().addMetadata(SkillInvocationTrace.METADATA_KEY, trace).build();
            var hook = new WealthPurchaseGraphConfig.ConfirmationSkillMetrics(meters);
            var state = new OverAllState(hook.beforeAgent(new OverAllState(), config).join());
            hook.afterAgent(state, config).join();
            trace.fail();
            trace.fail();
            trace.complete();
            trace.close();

            assertThat(meters.get("ai.skill.execution.total")
                    .tags("skill_name", "fund_purchase_confirmation", "outcome", "error").counter().count()).isEqualTo(1);
            assertThat(meters.find("ai.skill.execution.total").tag("outcome", "success").counter()).isNull();
            assertThat(meters.find("ai.skill.execution.duration").timer()).isNull();
        } finally {
            meters.close();
        }
    }

    @Test
    void skillSuccessKeepsHookTimingAndAnOuterFailureDoesNotReopenTheTerminal() {
        var clock = new MockClock();
        var meters = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
        try {
            var trace = new SkillInvocationTrace(Context.root());
            var config = RunnableConfig.builder().addMetadata(SkillInvocationTrace.METADATA_KEY, trace).build();
            var hook = new WealthPurchaseGraphConfig.ConfirmationSkillMetrics(meters);
            var state = new OverAllState(hook.beforeAgent(new OverAllState(), config).join());
            clock.add(Duration.ofMillis(410));
            hook.afterAgent(state, config).join();
            clock.add(Duration.ofMillis(90));
            hook.afterAgent(state, config).join();
            trace.complete();
            trace.complete();
            trace.fail();

            assertThat(meters.get("ai.skill.execution.total").tag("outcome", "success").counter().count()).isEqualTo(1);
            assertThat(meters.find("ai.skill.execution.total").tag("outcome", "error").counter()).isNull();
            var timer = meters.get("ai.skill.execution.duration").tag("skill_name", "fund_purchase_confirmation").timer();
            assertThat(timer.count()).isEqualTo(1);
            assertThat(timer.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(410);
        } finally {
            meters.close();
        }
    }

    @Test
    void failureBeforeEntryDoesNotEmitAnExecutionTerminal() {
        var meters = new SimpleMeterRegistry();
        try {
            var trace = new SkillInvocationTrace(Context.root());
            var config = RunnableConfig.builder().addMetadata(SkillInvocationTrace.METADATA_KEY, trace).build();
            var hook = new WealthPurchaseGraphConfig.ConfirmationSkillMetrics(meters);
            hook.afterAgent(new OverAllState(), config).join();
            trace.fail();

            assertThat(meters.find("ai.skill.execution.total").counters()).isEmpty();
        } finally {
            meters.close();
        }
    }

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

        String text = result.get("_outputContent").toString();
        assertThat(text).startsWith("您的基金购买申请已受理。\n\n")
                .contains("基金名称：稳利宝稳健版", "购买金额：10000 元", "扣款账户：尾号1234",
                        "申购费率：0.12%", "申购费：12.00 元", "订单编号：ORD-1")
                .endsWith("订单状态：ACCEPTED")
                .doesNotContain("（模拟）", "此回执仅供演示。");
        assertAcceptedOutput(result, text);
    }

    @Test
    void englishReceiptUsesProjectedNames() {
        Map<String, Object> result = WealthPurchaseGraphConfig.purchaseReceipt(
                "ACCEPTED", "稳利宝稳健版", "10000", "ORD-1", "尾号****1234 储蓄卡", "12.00", "0.0012", "en-US");
        String text = result.get("_outputContent").toString();
        assertThat(text).startsWith("Your fund purchase request has been accepted.\n\n")
                .contains("Fund: Steady Gain Balanced", "Amount: CNY 10000", "Debit account: Debit card ****1234",
                        "Subscription fee rate: 0.12%", "Subscription fee: CNY 12.00", "Order ID: ORD-1")
                .endsWith("Status: ACCEPTED")
                .doesNotContain("稳利宝", "储蓄卡", "您的基金", "simulation", "demonstration only");
        assertAcceptedOutput(result, text);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "zh-CN | PROCESSING | 您的基金购买正在处理中。 | 请勿重复提交，请通过手机银行 APP 查看最新状态。",
            "zh-CN | FAILED | 您的基金购买未成功。 | 如有疑问，请联系客服。",
            "en-US | PROCESSING | Your fund purchase is being processed. | Do not submit again. Check the latest status in the mobile banking app.",
            "en-US | FAILED | Your fund purchase was not completed. | Contact customer service if you need help."
    })
    void nonAcceptedReceiptKeepsStatusGuidance(String locale, String status, String heading, String guidance) {
        Map<String, Object> result = WealthPurchaseGraphConfig.purchaseReceipt(
                status, "稳利宝稳健版", "10000", "ORD-1", "尾号1234", "12.00", "0.0012", locale);

        assertThat(result.get("_outputContent").toString()).startsWith(heading)
                .endsWith(status + "\n\n" + guidance);
        assertThat(result).doesNotContainKeys("_businessType", "_businessResultCode");
    }

    private static void assertAcceptedOutput(Map<String, Object> result, String text) {
        assertThat(result).containsEntry("_businessType", "WEALTH_PURCHASE")
                .containsEntry("_businessResultCode", "ACCEPTED")
                .containsEntry("_summaryContent", "WEALTH_PURCHASE: 稳利宝稳健版 10000元 orderId=ORD-1 status=ACCEPTED");
        Object response = ((Flux<?>) result.get("streaming_output")).blockLast(Duration.ofSeconds(2));
        assertThat(response).isInstanceOfSatisfying(ChatResponse.class, item ->
                assertThat(item.getResult().getOutput().getText()).isEqualTo(text));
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
