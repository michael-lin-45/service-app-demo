package com.mobileagent.app.workflow;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class WealthPurchaseReceiptOutputTest {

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
}
