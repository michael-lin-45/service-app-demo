package com.mobileagent.app.workflow;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WealthPurchaseAmountQuestionTest {

    @Test
    void includesProductMinimumWhenTheEligibilityGateProvidesIt() {
        assertThat(WealthPurchaseGraphConfig.amountQuestion("10000"))
                .isEqualTo("请问您要购买多少金额？（起购金额10000元）");
    }

    @Test
    void keepsTheGenericQuestionWhenMinimumIsUnavailable() {
        assertThat(WealthPurchaseGraphConfig.amountQuestion(null))
                .isEqualTo("请问您要购买多少金额？");
    }
}
