package com.bankdemo.jiuwen.workflow;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkflowReadonlyCardsTest {
    @Test
    void completedBalanceOnlyShowsTheAvailableAmountAndSourceLabel() {
        var card = WorkflowReadonlyCards.from(BankWorkflowPlans.BALANCE, result(Map.of(
                "status", "COMPLETED", "sourceTool", BankWorkflowBalanceTool.SOURCE_TOOL,
                "account", "尾号****1234 储蓄卡", "balance", "85300.50", "currency", "CNY"))).get(0);
        assertEquals("account", card.get("kind"));
        assertEquals(Map.of("accountLabel", "尾号****1234 储蓄卡", "currency", "CNY", "available", "85300.50"), card.get("account"));
        assertFalse(card.containsKey("actions"));
        assertFalse(card.containsKey("interaction"));
    }

    @Test
    void navAndCurrencySurviveWithoutInheritingPurchaseFlags() {
        var card = WorkflowReadonlyCards.from(BankWorkflowPlans.WEALTH, result(Map.of("status", "COMPLETED",
                "recommendations", List.of(Map.of("product", "示例基金", "code", "001051", "risk", "R1",
                        "nav", "1.0234", "minAmount", "100.00", "currency", "CNY",
                        "buyEnabled", true, "purchaseCapability", "PURCHASABLE"))))).get(0);
        assertEquals("products", card.get("kind"));
        assertEquals(List.of(Map.of("name", "示例基金", "code", "001051", "riskLevel", "R1",
                "nav", "1.0234", "minInvest", "100.00 CNY", "buyEnabled", false)), card.get("products"));
        assertFalse(card.containsKey("interaction"));
    }

    @Test
    void sharedSpringProductFieldsSurviveTheReadonlyCardProjection() {
        var card = WorkflowReadonlyCards.from(BankWorkflowPlans.WEALTH, result(Map.of("status", "COMPLETED",
                "recommendations", List.of(Map.of("product", "稳健理财甲", "code", "SPRING-01", "risk", "R2",
                        "riskLabel", "中低风险", "annualRate", "3.5%", "yieldText", "3.5%", "term", "灵活申赎",
                        "minInvest", "100.00 CNY", "fee", "0.1%", "assets", "国债"))))).get(0);
        assertEquals(List.of(Map.of("name", "稳健理财甲", "code", "SPRING-01", "buyEnabled", false,
                "riskLevel", "R2", "riskLabel", "中低风险", "term", "灵活申赎", "yieldText", "3.5%",
                "minInvest", "100.00 CNY", "fee", "0.1%", "assets", "国债")), card.get("products"));
    }

    @Test
    void failedWrongSourceOrWrongPlanCannotCreateCards() {
        assertTrue(WorkflowReadonlyCards.from(BankWorkflowPlans.BALANCE, result(Map.of(
                "status", "FAILED", "balance", "1.00", "currency", "CNY"))).isEmpty());
        assertTrue(WorkflowReadonlyCards.from(BankWorkflowPlans.BALANCE, result(Map.of("status", "COMPLETED",
                "sourceTool", "unbound", "account", "label", "balance", "1.00", "currency", "CNY"))).isEmpty());
        assertTrue(WorkflowReadonlyCards.from("bank.wealth.purchase.v1", result(Map.of(
                "status", "COMPLETED", "recommendations", List.of(Map.of("product", "A", "code", "001051"))))).isEmpty());
        assertTrue(WorkflowReadonlyCards.from(BankWorkflowPlans.WEALTH, Map.of("other", result(Map.of(
                "status", "COMPLETED", "recommendations", List.of(Map.of("product", "A", "code", "001051")))))).isEmpty());
    }

    private static Map<String, Object> result(Map<String, Object> data) {
        return Map.of("result", Map.of("errCode", 0, "data", data));
    }
}
