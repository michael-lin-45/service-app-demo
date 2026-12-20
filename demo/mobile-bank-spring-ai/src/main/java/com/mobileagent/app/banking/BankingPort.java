package com.mobileagent.app.banking;

import com.mobileagent.app.mock.MockBankingService;

import java.math.BigDecimal;
import java.util.function.Consumer;

/**
 * Banking operations used by L2 graphs. Demo data lives in {@link MockBankingService}.
 */
public interface BankingPort {

    MockBankingService.TransferResult executeTransfer(String receiver, BigDecimal amount, String purpose);

    MockBankingService.BillQueryResult queryBill(String timePeriod, String expenseType);

    /** 未提供语言的实现沿用原有中文输出。 */
    default MockBankingService.BillQueryResult queryBill(String timePeriod, String expenseType, String locale) {
        return queryBill(timePeriod, expenseType);
    }

    MockBankingService.WealthFilterResult wealthFilter(String riskLevel, String productType, String focusArea);

    /** Implementations without a native branch observation return their normal result. */
    default MockBankingService.WealthFilterResult wealthFilter(String riskLevel, String productType, String focusArea,
                                                               Consumer<WealthFilterFacts> observation) {
        return wealthFilter(riskLevel, productType, focusArea);
    }

    record WealthFilterFacts(String riskBranch, int appendedProducts) {}

    MockBankingService.WealthFilterResult wealthFilter(String riskLevel, String productType, String focusArea, String locale);

    default MockBankingService.WealthFilterResult wealthFilter(String riskLevel, String productType, String focusArea,
                                                               String locale, Consumer<WealthFilterFacts> observation) {
        return wealthFilter(riskLevel, productType, focusArea, locale);
    }

    MockBankingService.WealthInterpretResult wealthInterpret(String productName);

    MockBankingService.WealthInterpretResult wealthInterpret(String productName, String locale);

    MockBankingService.WealthPurchaseResult wealthPurchase(String productName, BigDecimal shareCount);

    MockBankingService.AccountBalanceResult accountBalanceQuery();

    MockBankingService.AccountBalanceResult accountBalanceQuery(String locale);

    MockBankingService.RiskAssessmentResult riskAssessment(String ageRange, String incomeStability,
                                                           String investmentExperience, String lossTolerance);

    MockBankingService.PortfolioCompareResult portfolioCompare(String product1, String product2);
}
