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
}
