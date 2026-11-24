/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 账户归属与「工具查询即唯一数据来源」的直接验证：
 * 客户隔离、默认账户缺失、数据源失败、只读打开、以及工具输出与展示值同源。
 */
class AccountOwnershipAndBalanceChainTest {

    @TempDir
    Path temporary;

    @AfterEach
    void clearConfiguration() {
        AccountTestDatabase.clear();
    }

    @Test
    void defaultAccountIsLookedUpInsideTheConfiguredCustomerOnly() throws Exception {
        Path db = AccountTestDatabase.seedRows(temporary,
                AccountTestDatabase.row(AccountTruthProvider.DEMO_DEFAULT_ACCOUNT_ID,
                        AccountTruthProvider.DEMO_CUSTOMER_ID, "尾号****1234 储蓄卡", "1234", "85300.50", "ACTIVE", true),
                AccountTestDatabase.row("ACC_HUANG_01", "黄某", "尾号****8888 理财户", "8888",
                        "350000.00", "ACTIVE", true));
        AccountTestDatabase.install(db);

        AccountTruthProvider.Lookup lookup = AccountTruthProvider.lookup(null);

        assertThat(lookup.ok()).isTrue();
        assertThat(lookup.facts().accountId()).isEqualTo(AccountTruthProvider.DEMO_DEFAULT_ACCOUNT_ID);
        assertThat(lookup.facts().customerId()).isEqualTo(AccountTruthProvider.DEMO_CUSTOMER_ID);
        assertThat(lookup.facts().availableBalance()).isEqualByComparingTo("85300.50");
    }

    @Test
    void missingDefaultAccountNeverFallsBackToAnotherCustomer() throws Exception {
        Path db = AccountTestDatabase.seedRows(temporary,
                AccountTestDatabase.row(AccountTruthProvider.DEMO_DEFAULT_ACCOUNT_ID,
                        AccountTruthProvider.DEMO_CUSTOMER_ID, "尾号****1234 储蓄卡", "1234", "85300.50", "DISABLED", true),
                AccountTestDatabase.row("ACC_HUANG_01", "黄某", "尾号****8888 理财户", "8888",
                        "350000.00", "ACTIVE", true));
        AccountTestDatabase.install(db);

        AccountTruthProvider.Lookup lookup = AccountTruthProvider.lookup(null);

        assertThat(lookup.status()).isEqualTo(AccountTruthProvider.Status.NO_ACCOUNT);
        assertThat(lookup.code()).isEqualTo(AccountTruthProvider.CODE_NO_ACCOUNT);
        assertThat(lookup.facts()).isNull();
        assertThat(lookup.detail()).contains("customer=" + AccountTruthProvider.DEMO_CUSTOMER_ID);
    }

    @Test
    void explicitlyRequestedAccountMustBelongToTheConfiguredCustomer() throws Exception {
        Path db = AccountTestDatabase.seedRows(temporary,
                AccountTestDatabase.row(AccountTruthProvider.DEMO_DEFAULT_ACCOUNT_ID,
                        AccountTruthProvider.DEMO_CUSTOMER_ID, "尾号****1234 储蓄卡", "1234", "85300.50", "ACTIVE", true),
                AccountTestDatabase.row("ACC_HUANG_01", "黄某", "尾号****8888 理财户", "8888",
                        "350000.00", "ACTIVE", true));
        AccountTestDatabase.install(db);

        AccountTruthProvider.Lookup lookup = AccountTruthProvider.lookup("ACC_HUANG_01");

        assertThat(lookup.status()).isEqualTo(AccountTruthProvider.Status.NO_ACCOUNT);
        assertThat(lookup.code()).isEqualTo(AccountTruthProvider.CODE_NO_ACCOUNT);
        assertThat(lookup.facts()).isNull();
    }

    @Test
    void explicitAccountInsideTheCustomerMatchesByIdAndByLabel() throws Exception {
        Path db = AccountTestDatabase.seedRows(temporary,
                AccountTestDatabase.row(AccountTruthProvider.DEMO_DEFAULT_ACCOUNT_ID,
                        AccountTruthProvider.DEMO_CUSTOMER_ID, "尾号****1234 储蓄卡", "1234", "85300.50", "ACTIVE", true),
                AccountTestDatabase.row("ACC_SHEN_02", AccountTruthProvider.DEMO_CUSTOMER_ID,
                        "尾号****5678 理财户", "5678", "200000.00", "ACTIVE", false));
        AccountTestDatabase.install(db);

        AccountTruthProvider.Lookup byId = AccountTruthProvider.lookup("ACC_SHEN_02");
        AccountTruthProvider.Lookup byLabel = AccountTruthProvider.lookup("尾号****5678 理财户");

        assertThat(byId.facts().accountId()).isEqualTo("ACC_SHEN_02");
        assertThat(byId.facts().availableBalance()).isEqualByComparingTo("200000.00");
        assertThat(byLabel.facts().accountId()).isEqualTo("ACC_SHEN_02");
    }

    @Test
    void unavailableDatabaseIsReportedAsSourceUnavailable() throws Exception {
        System.setProperty(AccountTruthProvider.DB_PROPERTY,
                temporary.resolve("absent-" + System.nanoTime() + ".db").toAbsolutePath().toString());

        AccountTruthProvider.Lookup lookup = AccountTruthProvider.lookup(null);

        assertThat(lookup.status()).isEqualTo(AccountTruthProvider.Status.SOURCE_UNAVAILABLE);
        assertThat(lookup.code()).isEqualTo(AccountTruthProvider.CODE_SOURCE_UNAVAILABLE);
        assertThat(lookup.message()).contains("账户数据源不可用");
    }

    @Test
    void nonCnyAccountIsNotEvaluableAndNeverReturnsItsAmountAsRmb() throws Exception {
        Path db = AccountTestDatabase.seedRows(temporary,
                AccountTestDatabase.row(AccountTruthProvider.DEMO_DEFAULT_ACCOUNT_ID,
                        AccountTruthProvider.DEMO_CUSTOMER_ID, "尾号****1234 外币户", "1234",
                        "999.99", "USD", "ACTIVE", true));
        AccountTestDatabase.install(db);

        Map<String, Object> toolOutput = BankWorkflowBalanceTool.execute(Map.of("account", "当前账户"));
        assertThat(toolOutput).containsEntry("status", "NOT_EVALUABLE")
                .containsEntry("errorCode", AccountTruthProvider.CODE_CURRENCY_NOT_EVALUABLE)
                .doesNotContainKeys("balance", "totalBalance", "accountId");

        Map<String, Object> business = formattedData(toolOutput);
        assertThat(business).containsEntry("status", "NOT_EVALUABLE")
                .containsEntry("sourceStatus", "NOT_EVALUABLE")
                .containsEntry("errorCode", AccountTruthProvider.CODE_CURRENCY_NOT_EVALUABLE)
                .doesNotContainKey("balance");
        assertThat(String.valueOf(business.get("message"))).contains("人民币（CNY）", "USD");
    }

    @Test
    void malformedCurrencyAndMalformedBalanceAreRejectedWithoutAnAmount() throws Exception {
        Path currencyDb = AccountTestDatabase.seedRows(temporary,
                AccountTestDatabase.row(AccountTruthProvider.DEMO_DEFAULT_ACCOUNT_ID,
                        AccountTruthProvider.DEMO_CUSTOMER_ID, "尾号****1234 异常账户", "1234",
                        "999.99", "US$", "ACTIVE", true));
        AccountTestDatabase.install(currencyDb);

        Map<String, Object> invalidCurrency = BankWorkflowBalanceTool.execute(Map.of("account", "当前账户"));
        assertThat(invalidCurrency).containsEntry("status", "FAILED")
                .containsEntry("errorCode", AccountTruthProvider.CODE_INVALID_CURRENCY)
                .doesNotContainKey("balance");

        Path amountDb = AccountTestDatabase.seed(temporary, "12.34");
        AccountTestDatabase.execute(amountDb,
                "UPDATE customer_account SET balance = '1,000.00' WHERE account_id = '"
                        + AccountTruthProvider.DEMO_DEFAULT_ACCOUNT_ID + "'");
        AccountTestDatabase.install(amountDb);

        Map<String, Object> invalidBalance = BankWorkflowBalanceTool.execute(Map.of("account", "当前账户"));
        assertThat(invalidBalance).containsEntry("status", "FAILED")
                .containsEntry("errorCode", AccountTruthProvider.CODE_INVALID_BALANCE)
                .doesNotContainKeys("balance", "totalBalance");
    }

    @Test
    void realZeroBalanceIsAValidCompletedCnyResult() throws Exception {
        Path db = AccountTestDatabase.seed(temporary, "0.00");
        AccountTestDatabase.install(db);

        Map<String, Object> toolOutput = BankWorkflowBalanceTool.execute(Map.of("account", "当前账户"));

        assertThat(toolOutput).containsEntry("status", "COMPLETED").containsEntry("balance", "0.00");
        Map<String, Object> business = formattedData(toolOutput);
        assertThat(business).containsEntry("status", "COMPLETED").containsEntry("balance", "0.00");
        assertThat(String.valueOf(business.get("message"))).contains("可用余额：0.00元");
    }

    @Test
    void readOnlyConnectionRejectsWrites() throws Exception {
        Path db = AccountTestDatabase.seed(temporary, "85300.50");
        String before = AccountTestDatabase.balance(db);

        try (Connection connection = AccountTruthProvider.openReadOnly(db.toString());
             Statement statement = connection.createStatement()) {
            assertThatThrownBy(() -> statement.execute(
                    "UPDATE customer_account SET balance = 1 WHERE account_id = '" + AccountTruthProvider.DEMO_DEFAULT_ACCOUNT_ID + "'"))
                    .isInstanceOf(SQLException.class);
        }
        assertThat(AccountTestDatabase.balance(db)).isEqualTo(before);
    }

    @Test
    void toolOutputAndDisplayedBalanceComeFromTheSameSingleQuery() throws Exception {
        Path db = AccountTestDatabase.seed(temporary, "4321.00");
        AccountTestDatabase.install(db);

        Map<String, Object> toolOutput = BankWorkflowBalanceTool.execute(Map.of("account", "工资卡"));
        assertThat(toolOutput.get("status")).isEqualTo("COMPLETED");
        assertThat(toolOutput.get("balance")).isEqualTo("4321.00");

        // 数据源此时被停用：若格式化节点再查一次库，展示会变成「无可用账户」；
        // 仍渲染出 4321.00 即证明展示只消费工具那一次查询结果。
        AccountTestDatabase.execute(db, "UPDATE customer_account SET status = 'DISABLED'");
        String message = formattedMessage(toolOutput);

        assertThat(message).contains("可用余额：4321.00元");
        assertThat(message).doesNotContain("12800");
        assertThat(message).doesNotContain("无可用账户");
    }

    @Test
    void datasourceFailureIsPropagatedToTheBusinessResultWithAnExplicitCode() throws Exception {
        System.setProperty(AccountTruthProvider.DB_PROPERTY,
                temporary.resolve("absent-" + System.nanoTime() + ".db").toAbsolutePath().toString());

        Map<String, Object> toolOutput = BankWorkflowBalanceTool.execute(Map.of("account", "储蓄卡"));
        assertThat(toolOutput.get("status")).isEqualTo("FAILED");
        assertThat(toolOutput.get("errorCode")).isEqualTo(AccountTruthProvider.CODE_SOURCE_UNAVAILABLE);

        Map<String, Object> business = formattedData(toolOutput);

        assertThat(business.get("status")).isEqualTo("FAILED");
        assertThat(business.get("errorCode")).isEqualTo(AccountTruthProvider.CODE_SOURCE_UNAVAILABLE);
        assertThat(String.valueOf(business.get("message"))).contains("账户数据源不可用");
        assertThat(business).doesNotContainKey("balance");
    }

    @Test
    void incompleteToolPayloadNeverProducesAFabricatedNumber() throws Exception {
        Map<String, Object> business = formattedData(Map.of("status", "COMPLETED", "account", "当前账户"));

        assertThat(business.get("status")).isEqualTo("FAILED");
        assertThat(business.get("errorCode")).isEqualTo(BankWorkflowBalanceTool.CODE_INVALID_RESULT);
        assertThat(business).doesNotContainKey("balance");
    }

    @Test
    void failedMoneyLookupDoesNotCountAsACompletedBusinessResult() throws Exception {
        Path db = AccountTestDatabase.seedRows(temporary,
                AccountTestDatabase.row(AccountTruthProvider.DEMO_DEFAULT_ACCOUNT_ID,
                        AccountTruthProvider.DEMO_CUSTOMER_ID, "尾号****1234 储蓄卡", "1234", "85300.50", "DISABLED", true));
        AccountTestDatabase.install(db);

        Map<String, Object> toolOutput = BankWorkflowBalanceTool.execute(Map.of("account", "储蓄卡"));
        Map<String, Object> business = formattedData(toolOutput);

        assertThat(business.get("status")).isEqualTo("FAILED");
        assertThat(business.get("errorCode")).isEqualTo(AccountTruthProvider.CODE_NO_ACCOUNT);
        assertThat(String.valueOf(business.get("message"))).contains("无可用账户");
    }

    private static Map<String, Object> formattedData(Map<String, Object> toolOutput) {
        var result = new BankWorkflowComponents("format_balance").invoke(
                Map.of("result", Map.of("errCode", 0, "data", toolOutput)),
                (com.openjiuwen.core.session.NodeSessionApi) null, null);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) ((Map<?, ?>) result).get("data");
        return data;
    }

    private static String formattedMessage(Map<String, Object> toolOutput) {
        return String.valueOf(formattedData(toolOutput).get("message"));
    }

    @Test
    void explicitRelativeDbPathIsRejectedWithoutAutoDiscoveryFallback() throws Exception {
        // 真库在临时目录里，显式配置却给了相对路径：必须判不可用，不能按 cwd 变换读到别处。
        AccountTestDatabase.seed(temporary, "85300.50");
        System.setProperty(AccountTruthProvider.DB_PROPERTY, "relative/customer_risk.db");

        assertThatThrownBy(AccountTruthProvider::configuredLocation)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("完整绝对路径");

        AccountTruthProvider.Listing listing = AccountTruthProvider.accounts();
        assertThat(listing.status()).isEqualTo(AccountTruthProvider.Status.SOURCE_UNAVAILABLE);
        assertThat(listing.code()).isEqualTo(AccountTruthProvider.CODE_SOURCE_UNAVAILABLE);
        assertThat(listing.accounts()).isEmpty();
    }

}
