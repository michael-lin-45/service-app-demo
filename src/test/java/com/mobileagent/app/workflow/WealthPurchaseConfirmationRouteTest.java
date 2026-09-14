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
    void fillsPreviewWhenAgentLeftNoQuestion() {
        assertThat(WealthPurchaseGraphConfig.confirmationQuestion(null, "基金名称: 稳利宝\n购买金额: 10000 元"))
                .contains("请确认以下购买信息")
                .contains("稳利宝");
        assertThat(WealthPurchaseGraphConfig.confirmationQuestion("请复述三要素", "preview"))
                .isEqualTo("请复述三要素");
    }
}
