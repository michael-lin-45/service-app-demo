package com.mobileagent.app.router.registry;

import com.mobileagent.app.data.SubGraphProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SubGraphRegistryGuessIntentTest {

    private SubGraphRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new SubGraphRegistry(new SubGraphProperties());
    }

    @Test
    void purchaseWithProductAndAmountIsWealthPurchase() {
        assertThat(registry.guessIntentFromInput("我要购买稳利宝稳健版，金额10000元"))
                .isEqualTo("WEALTH_PURCHASE");
    }

    @Test
    void buyInVerbIsWealthPurchase() {
        assertThat(registry.guessIntentFromInput("帮我买入朝朝盈"))
                .isEqualTo("WEALTH_PURCHASE");
    }

    @Test
    void browsingWhatCanBuyIsNotPurchase() {
        assertThat(registry.guessIntentFromInput("有什么理财可以买"))
                .isNotEqualTo("WEALTH_PURCHASE");
    }

    @Test
    void genericWealthProductQuestionNoLongerFallsBackToInterpret() {
        assertThat(registry.guessIntentFromInput("理财产品怎么样"))
                .isEqualTo("WEALTH")
                .isNotEqualTo("WEALTH_INTERPRET");
    }

    @Test
    void compareWithoutProductSlotsStaysInPortfolioCompare() {
        assertThat(registry.guessIntentFromInput("帮我对比一下这两只基金"))
                .isEqualTo("WEALTH_PORTFOLIO_COMPARE");
        assertThat(registry.guessIntentFromInput("Compare these two funds for me"))
                .isEqualTo("WEALTH_PORTFOLIO_COMPARE");
    }

    @Test
    void marketLevelComparisonIsNotPortfolioCompare() {
        assertThat(registry.guessIntentFromInput("哪个板块涨得最多"))
                .isNotEqualTo("WEALTH_PORTFOLIO_COMPARE");
    }

    @Test
    void negatedPurchaseDoesNotWinOverCompare() {
        assertThat(registry.guessIntentFromInput("我不买，只对比这两只基金"))
                .isNotEqualTo("WEALTH_PURCHASE");
    }
}
