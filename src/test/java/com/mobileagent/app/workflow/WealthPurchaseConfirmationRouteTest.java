package com.mobileagent.app.workflow;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WealthPurchaseConfirmationRouteTest {

    @Test
    void waitsForConfirmWhenAgentSkipsAskUserAfterAccountPick() {
        assertThat(WealthPurchaseGraphConfig.confirmationNext(false, false)).isEqualTo("NEED_CONFIRM");
        assertThat(WealthPurchaseGraphConfig.confirmationNext(null, true)).isEqualTo("NEED_CONFIRM");
        assertThat(WealthPurchaseGraphConfig.confirmationNext(true, false)).isEqualTo("NEED_CONFIRM");
    }

    @Test
    void proceedsOnlyWhenConfirmedAndValidated() {
        assertThat(WealthPurchaseGraphConfig.confirmationNext(true, true)).isEqualTo("PASS");
    }

    @Test
    void formatsTheBoundPreviewForTheSharedClient() {
        assertThat(WealthPurchaseGraphConfig.confirmationQuestion("基金名称: 稳利宝\n购买金额: 10000 元", "zh-CN"))
                .contains("请确认以下购买信息")
                .contains("稳利宝");
    }

    @Test
    void projectsTheBoundPreviewToEnglish() {
        String preview = "基金名称: 汇添富蓝筹稳健混合\n基金代码: 519066\n购买金额: 10000.0 元\n"
                + "扣款账户: 尾号****1234 储蓄卡\n预计份额: 4263.3";
        String question = WealthPurchaseGraphConfig.confirmationQuestion(preview, "en-US");
        assertThat(question)
                .contains("Please confirm this purchase")
                .contains("Fund: China Universal Blue-chip Steady Blend")
                .contains("Code: 519066")
                .contains("Amount: CNY 10000.0")
                .contains("Debit account: Debit card ****1234")
                .contains("Estimated units: 4263.3")
                .doesNotContain("汇添富");
    }

    @Test
    void missingPreviewDoesNotInviteConfirmation() {
        assertThat(WealthPurchaseGraphConfig.confirmationQuestion(null, "en-US"))
                .isEqualTo("Trade assembly failed. Please try again later.");
    }
}
