/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.core.foundation.tool.Tool;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** P10 夹具接缝（真实执行路径）与购买链确定性兜底的离线证据。 */
class P10SeamAndPurchaseGuardsTest {

    private static final String DATASET = """
            {"expectationSource":"fixture","demoOnly":true,
             "records":{"account":{"balance":"12345.67","availableBalance":"12000.00","currency":"CNY"},
              "products":[
               {"id":"P-WL-001","name":"稳健增利A","currency":"CNY","minAmount":"10000.00","annualRatePct":"3.25","risk":"R2"},
               {"id":"P-CASH-002","name":"现金管理B","currency":"CNY","minAmount":"1000.00","annualRatePct":"1.85","risk":"R1"},
               {"id":"P-ENH-003","name":"增强收益C","currency":"CNY","minAmount":"5000.00","annualRatePct":"4.10","risk":"R3"}]}}
            """;

    @TempDir
    Path temporary;

    @AfterEach
    void clearSeamProperties() {
        System.clearProperty(P10BusinessFixture.ENABLED_PROPERTY);
        System.clearProperty(P10BusinessFixture.DATASET_PROPERTY);
        System.clearProperty(P10BusinessFixture.ROOT_PROPERTY);
        AccountTestDatabase.clear();
    }

    private Path writeDataset() throws Exception {
        Path root = temporary.resolve("tmp").resolve("test");
        Path directory = root.resolve("p10-seam-" + System.nanoTime());
        Files.createDirectories(directory);
        Path dataset = directory.resolve("dataset.json");
        Files.writeString(dataset, DATASET, StandardCharsets.UTF_8);
        System.setProperty(P10BusinessFixture.ENABLED_PROPERTY, "true");
        System.setProperty(P10BusinessFixture.ROOT_PROPERTY, root.toString());
        System.setProperty(P10BusinessFixture.DATASET_PROPERTY, dataset.toString());
        return dataset;
    }

    @Test
    void balanceComesFromTheDbTruthWhenTheSeamIsOff() throws Exception {
        Path db = AccountTestDatabase.seed(temporary, "20500.00");
        AccountTestDatabase.install(db);
        String message = balanceMessage();
        assertTrue(message.contains("可用余额：" + AccountTestDatabase.balance(db) + "元"), message);
        assertFalse(message.contains("328650.00"), message);
        assertFalse(message.contains("78650.00"), message);
        assertFalse(message.contains("总资产"), message);
    }

    @Test
    void seamOnDoesNotDriveBalanceBecauseTheDbIsTheOnlyTruth() throws Exception {
        writeDataset();
        Path db = AccountTestDatabase.seed(temporary, "20500.00");
        AccountTestDatabase.install(db);
        String message = balanceMessage();
        assertTrue(message.contains("可用余额：" + AccountTestDatabase.balance(db) + "元"), message);
        assertFalse(message.contains("12345.67"), "夹具金额不再作为余额来源: " + message);
        assertFalse(message.contains("12000.00"), message);
        assertFalse(message.contains("总资产"), message);
    }

    @Test
    void recommendationUsesTheCatalogWhenOffAndTheFixtureWhenOn() throws Exception {
        var off = products(Map.of("risk", "R2"));
        assertTrue(off.stream().anyMatch(row -> "稳利宝".equals(row.get("product"))), off.toString());

        writeDataset();
        var on = products(Map.of("risk", "R2"));
        assertEquals(3, on.size(), on.toString());
        assertEquals("稳健增利A", on.get(0).get("product"));
        assertEquals("3.25%", on.get(0).get("annualRate"));
        assertEquals("R2", on.get(0).get("risk"));
        assertEquals("中低风险", on.get(0).get("riskLabel"));
    }

    @Test
    void purchaseToolAcceptsAccountAndDerivesTheOrderIdFromTheIdempotencyKey() throws Exception {
        Tool tool = BankWorkflowPurchaseTool.extended();
        assertTrue(((Map<?, ?>) tool.getCard().getInputParams().get("properties"))
                .containsKey(BankWorkflowPurchaseTool.ACCOUNT));
        assertTrue(((Map<?, ?>) tool.getCard().getInputParams().get("properties"))
                .containsKey(BankWorkflowPurchaseTool.IDEMPOTENCY_KEY));

        String key = "sid-a|稳利宝稳健版|10000|尾号****1234 储蓄卡";
        Object result = tool.invoke(Map.of("product", "稳利宝稳健版", "amount", 10000,
                "account", "尾号****1234 储蓄卡", "idempotencyKey", key));
        Map<?, ?> body = (Map<?, ?>) result;
        assertEquals("尾号****1234 储蓄卡", body.get("account"), body.toString());
        assertEquals(BankWorkflowPurchaseTool.purchaseId(key), body.get("purchaseId"), body.toString());
        assertFalse("WP-DEMO-0001".equals(body.get("purchaseId")), body.toString());

        var formatted = (Map<?, ?>) new BankWorkflowComponents("format_purchase").invoke(
                Map.of("result", Map.of("errCode", 0, "data", body), "accountLabel", "未选账户"),
                (com.openjiuwen.core.session.NodeSessionApi) null, null);
        var receipt = (Map<?, ?>) formatted.get("data");
        assertEquals(Boolean.TRUE, receipt.get("simulated"));
        assertEquals(body.get("purchaseId"), receipt.get("purchaseId"));
        assertEquals("""
                您的理财购买申请已受理。

                产品名称：稳利宝稳健版
                购买金额：10000 元
                扣款账户：尾号****1234 储蓄卡
                订单编号：%s
                订单状态：ACCEPTED""".formatted(body.get("purchaseId")), receipt.get("message"));

        Object legacy = tool.invoke(Map.of("product", "稳利宝稳健版", "amount", 10000));
        assertEquals("WP-DEMO-0001", ((Map<?, ?>) legacy).get("purchaseId"), "旧调用方行为必须不变");
    }

    @Test
    void deterministicConfirmationGatesEveryGuardWithoutAModel() {
        var session = new WorkflowBankChatController.PurchaseSession("稳利宝稳健版", "10000");
        session.accountLabel = "尾号****1234 储蓄卡";

        assertEquals("CONFIRM", WorkflowBankChatController.deterministicConfirmation(
                "确认购买 10000元，尾号1234", session));
        assertEquals("UNCLEAR", WorkflowBankChatController.deterministicConfirmation(
                "就这样吧 10000元 尾号1234", session), "词表外输入不得当作确认");
        assertEquals("MISMATCH_AMOUNT", WorkflowBankChatController.deterministicConfirmation(
                "确认购买 1000元，尾号1234", session));
        assertEquals("MISMATCH_ACCOUNT", WorkflowBankChatController.deterministicConfirmation(
                "确认购买 10000元，尾号5678", session));
        assertEquals("ACCOUNT_UNOWNED", WorkflowBankChatController.deterministicConfirmation(
                "确认购买 10000元", new WorkflowBankChatController.PurchaseSession("稳利宝稳健版", "10000")));

        assertEquals("sid|稳利宝稳健版|10000|尾号****1234 储蓄卡",
                WorkflowBankChatController.purchaseIdempotencyKey("sid", session), "同会话同参数必须同键");
    }

    @Test
    void purchaseAuthorizationRejectsNegationQuestionsAndConditions() {
        var session = new WorkflowBankChatController.PurchaseSession("稳利宝稳健版", "10000", "WLB-WJ");
        session.accountLabel = "尾号****1234 储蓄卡";

        assertAll(
                () -> assertEquals("UNCLEAR", WorkflowBankChatController.deterministicConfirmation(
                        "我不确认购买10000元，尾号1234", session)),
                () -> assertEquals("UNCLEAR", WorkflowBankChatController.deterministicConfirmation(
                        "不要提交10000元，尾号1234", session)),
                () -> assertEquals("UNCLEAR", WorkflowBankChatController.deterministicConfirmation(
                        "如果合适我再确认10000元，尾号1234", session)),
                () -> assertEquals("UNCLEAR", WorkflowBankChatController.deterministicConfirmation(
                        "确认购买10000元，尾号1234？", session)),
                () -> assertEquals("UNCLEAR", WorkflowBankChatController.deterministicConfirmation(
                        "确认购买10000元，尾号1234，但先不要提交", session)),
                () -> assertEquals("UNCLEAR", WorkflowBankChatController.deterministicConfirmation(
                        "确认购买其他产品10000元，尾号1234", session)),
                () -> assertEquals("CONFIRM", WorkflowBankChatController.deterministicConfirmation(
                        "我确认购买稳利宝稳健版，金额1万元，扣款账户尾号1234。", session)),
                () -> assertEquals("CONFIRM", WorkflowBankChatController.deterministicConfirmation(
                        "确认购买产品 WLB-WJ，金额10000元，尾号1234", session)),
                () -> assertEquals("CONFIRM", WorkflowBankChatController.deterministicConfirmation("确认", session)));
    }

    @Test
    void mobileCardRestatementMatchesSelectedProductAmountAndAccount() {
        var session = new WorkflowBankChatController.PurchaseSession("招商中证白酒指数(LOF)A", "10000", "519066");
        session.accountLabel = "尾号****1234 储蓄卡";

        assertAll(
                () -> assertEquals("CONFIRM", WorkflowBankChatController.deterministicConfirmation(
                        "招商中证白酒指数A，购买10000元，扣款账户尾号1234", session)),
                () -> assertEquals("CONFIRM", WorkflowBankChatController.deterministicConfirmation(
                        "Buy 招商中证白酒指数A for CNY 10000, debit account ending 1234", session)),
                () -> assertEquals("CONFIRM", WorkflowBankChatController.deterministicConfirmation(
                        "Buy fund 519066 for CNY 10000, debit account ending 1234", session)),
                () -> assertEquals("UNCLEAR", WorkflowBankChatController.deterministicConfirmation(
                        "Buy fund 519067 for CNY 10000, debit account ending 1234", session)),
                () -> assertEquals("UNCLEAR", WorkflowBankChatController.deterministicConfirmation(
                        "招商中证白酒指数A，购买10000元，扣款账户尾号1234？", session)),
                () -> assertEquals("UNCLEAR", WorkflowBankChatController.deterministicConfirmation(
                        "If appropriate, Buy fund 519066 for CNY 10000, debit account ending 1234", session)),
                () -> assertEquals("MISMATCH_AMOUNT", WorkflowBankChatController.deterministicConfirmation(
                        "Buy fund 519066 for CNY 10001, debit account ending 1234", session)),
                () -> assertEquals("MISMATCH_ACCOUNT", WorkflowBankChatController.deterministicConfirmation(
                        "招商中证白酒指数A，购买10000元，扣款账户尾号5678", session)));
    }

    private static String balanceMessage() {
        // 先执行真实的 query_balance 工具边界（DB 查询），再由格式化节点消费同一次结果：
        // 展示值必须等于工具输出，format_balance 不再单独读库。
        Map<String, Object> toolOutput = BankWorkflowBalanceTool.execute(Map.of("account", "储蓄卡"));
        var result = (Map<?, ?>) new BankWorkflowComponents("format_balance").invoke(
                Map.of("result", Map.of("errCode", 0, "data", toolOutput)), (com.openjiuwen.core.session.NodeSessionApi) null, null);
        var envelope = (Map<?, ?>) result.get("data");
        return String.valueOf(envelope.get("message"));
    }

    @SuppressWarnings("unchecked")
    private static java.util.List<Map<String, Object>> products(Map<String, Object> inputs) {
        var envelope = (Map<?, ?>) new BankWorkflowComponents("filter_risk").invoke(inputs, (com.openjiuwen.core.session.NodeSessionApi) null, null);
        return (java.util.List<Map<String, Object>>) envelope.get("products");
    }
}
