package com.mobileagent.app.i18n;

import com.mobileagent.app.mock.MockBankingService;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import static org.assertj.core.api.Assertions.assertThat;

/** Mock-service layer only; does not claim Graph or native Python acceptance. */
class PurchaseAmountLocaleTest {
    @Test
    void codeAndBothDisplayNamesUseTheFrozenPriceInsteadOfTheDefault() {
        var banking = new MockBankingService();
        for (String identity : new String[] {"519066", "汇添富蓝筹稳健混合", "China Universal Blue-chip Steady Blend"}) {
            var receipt = banking.wealthPurchase(identity, new BigDecimal("8000"));
            assertThat(receipt.success()).isTrue();
            assertThat(receipt.unitPrice()).isEqualByComparingTo("1.2500");
            assertThat(receipt.shareCount()).isEqualByComparingTo("8000");
            assertThat(receipt.totalAmount()).isEqualByComparingTo("10000");
            assertThat(receipt.totalAmount()).isNotEqualByComparingTo("8000");
        }
    }
}
