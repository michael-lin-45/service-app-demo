package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class WealthPurchaseReceiptOutputTest {

    private static final String SCRIPT = "scripts/wealth/FUND_PURCHASE/fund_purchase.py";

    @Test
    void acceptedReceiptGoesThroughStreamingOutputAndBusinessResult() {
        Map<String, Object> result = WealthPurchaseGraphConfig.purchaseReceipt(
                "ACCEPTED", "稳利宝稳健版", "10000", "ORD-1", "尾号1234", "12.00", "0.0012");

        assertThat(result.get("_outputContent").toString())
                .contains("您的基金购买申请已受理（模拟）。", "此回执仅供演示。");
        assertThat(result.get("_businessType")).isEqualTo("WEALTH_PURCHASE");
        assertThat(result.get("_businessResultCode")).isEqualTo("ACCEPTED");
        assertThat(result.get("streaming_output")).isNotNull();
    }

    @Test
    void autoSelectedAccountIsKeptWithThePreview() {
        ScriptExecutor executor = mock(ScriptExecutor.class);
        WealthPurchaseGraphConfig graph = graph(executor);
        when(executor.execute(SCRIPT, "--action", "assembly_build", "--customer-id", "customer",
                "--fund-code", "FUND-1", "--amount", "10000", "--account-id", "ACC-1"))
                .thenReturn(ScriptExecutor.ScriptResult.success(
                        Map.of("passed", true, "mode", "transaction_enabled"),
                        Map.of("fundPurchase.debitAccount", "ACC-1", "fundPurchase.previewRef", "PV-1")));
        OverAllState state = new OverAllState(Map.of(
                "fundPurchase.customerId", "customer", "fundPurchase.fundCode", "FUND-1",
                "fundPurchase.amount", "10000", "fundPurchase.availableAccounts",
                "[{\"accountId\":\"ACC-1\",\"label\":\"account\"}]"));

        Map<String, Object> result = ReflectionTestUtils.invokeMethod(graph, "batchAssemblyNode", state);

        assertThat(result).containsEntry("fundPurchase.accountId", "ACC-1")
                .containsEntry("fundPurchase.debitAccount", "ACC-1")
                .containsEntry("fundPurchase.previewRef", "PV-1");
    }

    @Test
    void rejectsAChangedAccountBeforeExecutingAnyScript() {
        ScriptExecutor executor = mock(ScriptExecutor.class);
        WealthPurchaseGraphConfig graph = graph(executor);

        Map<String, Object> result = submit(graph, "ACC-OTHER");

        assertThat(result).containsEntry("_isFinal", true).doesNotContainKey("fundPurchase.orderId");
        verifyNoInteractions(executor);
    }

    @Test
    void exactlyOneConcurrentSubmissionReceivesAReceiptInTheSameProcess() throws Exception {
        ScriptExecutor executor = mock(ScriptExecutor.class);
        WealthPurchaseGraphConfig graph = graph(executor);
        CountDownLatch bothCheckedSale = new CountDownLatch(2);
        when(executor.execute(SCRIPT, "--action", "get_sale_facts", "--customer-id", "customer", "--fund-code", "FUND-1"))
                .thenAnswer(call -> {
                    bothCheckedSale.countDown();
                    if (!bothCheckedSale.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Both graph calls must reach the sale check before attempting submit");
                    }
                    return ScriptExecutor.ScriptResult.success(Map.of("isOnSale", true), Map.of());
                });
        when(executor.execute(SCRIPT, "--action", "submit", "--customer-id", "customer",
                "--confirmation-id", "PV-1", "--auth-id", "AUTH-1",
                "--account-id", "ACC-1", "--idempotency-key", "PV-1"))
                .thenReturn(ScriptExecutor.ScriptResult.success(
                        Map.of("orderId", "ORD-1", "orderStatus", "ACCEPTED", "accountId", "ACC-1"), Map.of()));
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> submit(graph, "ACC-1"));
            var second = pool.submit(() -> submit(graph, "ACC-1"));
            assertThat(List.of(first.get(8, TimeUnit.SECONDS), second.get(8, TimeUnit.SECONDS)))
                    .anySatisfy(result -> assertThat(result).containsEntry("fundPurchase.orderId", "ORD-1"))
                    .anySatisfy(result -> assertThat(result).containsEntry("_isFinal", true)
                            .doesNotContainKey("fundPurchase.orderId"));
        } finally {
            pool.shutdownNow();
        }
        verify(executor).execute(SCRIPT, "--action", "submit", "--customer-id", "customer",
                "--confirmation-id", "PV-1", "--auth-id", "AUTH-1",
                "--account-id", "ACC-1", "--idempotency-key", "PV-1");
    }

    private static WealthPurchaseGraphConfig graph(ScriptExecutor executor) {
        WealthPurchaseGraphConfig graph = new WealthPurchaseGraphConfig(
                null, null, null, new ObjectMapper(), null, null, null);
        ReflectionTestUtils.setField(graph, "scriptExecutor", executor);
        return graph;
    }

    private static Map<String, Object> submit(WealthPurchaseGraphConfig graph, String account) {
        OverAllState state = new OverAllState(Map.of(
                "fundPurchase.customerId", "customer", "fundPurchase.fundCode", "FUND-1",
                "fundPurchase.previewRef", "PV-1", "fundPurchase.authId", "AUTH-1",
                "fundPurchase.debitAccount", "ACC-1", "fundPurchase.accountId", account));
        return ReflectionTestUtils.invokeMethod(graph, "submitNode", state);
    }
}
