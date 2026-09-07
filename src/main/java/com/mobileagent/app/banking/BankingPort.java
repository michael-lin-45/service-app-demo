package com.mobileagent.app.banking;

import com.mobileagent.app.mock.MockBankingService;

import java.math.BigDecimal;

/**
 * Banking operations used by L2 graphs. Demo data lives in {@link MockBankingService}.
 */
public interface BankingPort {

    MockBankingService.TransferResult executeTransfer(String receiver, BigDecimal amount, String purpose);

    MockBankingService.BillQueryResult queryBill(String timePeriod, String expenseType);

    MockBankingService.WealthFilterResult wealthFilter(String riskLevel, String productType, String focusArea);

    MockBankingService.WealthInterpretResult wealthInterpret(String productName);

    MockBankingService.WealthPurchaseResult wealthPurchase(String productName, BigDecimal shareCount);

    MockBankingService.AccountBalanceResult accountBalanceQuery();

    MockBankingService.RiskAssessmentResult riskAssessment(String ageRange, String incomeStability,
                                                           String investmentExperience, String lossTolerance);

    MockBankingService.PortfolioCompareResult portfolioCompare(String product1, String product2);
}
