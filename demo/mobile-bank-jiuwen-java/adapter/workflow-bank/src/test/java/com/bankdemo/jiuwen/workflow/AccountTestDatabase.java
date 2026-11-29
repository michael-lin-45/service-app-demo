/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 单测用账户真源：临时 SQLite 库只建 {@code customer_account} 一表，按需播种若干账户，
 * 再把 {@link AccountTruthProvider} 指向它。断言期望值用 {@link #balance(Path)} 从库读回，
 * 因此断言取的是 provider 实际值，而不是字面量常量。
 */
final class AccountTestDatabase {

    private AccountTestDatabase() { }

    /** 建库并写入一条属于演示客户的 ACTIVE 默认账户（{@value AccountTruthProvider#DEMO_DEFAULT_ACCOUNT_ID}）。 */
    static Path seed(Path directory, String availableBalance) throws Exception {
        return seedRows(directory, row(AccountTruthProvider.DEMO_DEFAULT_ACCOUNT_ID,
                AccountTruthProvider.DEMO_CUSTOMER_ID, "尾号****1234 储蓄卡", "1234",
                availableBalance, "ACTIVE", true));
    }

    /**
     * 建库并按给定行播种。
     *
     * @param rows 每行形如 {@code ('ACC_SHEN_01','沈砚','DEBIT_CARD','尾号****1234 储蓄卡','1234',85300.50,'CNY','ACTIVE',1)}
     */
    static Path seedRows(Path directory, String... rows) throws Exception {
        Path file = directory.resolve("account-truth-" + System.nanoTime() + ".db");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE customer_account (account_id TEXT PRIMARY KEY, customer_id TEXT,"
                    + " account_type TEXT, account_label TEXT, account_last4 TEXT, balance NUMERIC,"
                    + " currency TEXT, status TEXT, is_default INTEGER)");
            for (String row : rows) {
                statement.execute("INSERT INTO customer_account VALUES " + row);
            }
        }
        return file;
    }

    /** 一行 {@code customer_account} 的 SQL 字面量（仅测试使用）。 */
    static String row(String accountId, String customerId, String label, String last4,
                      String balance, String status, boolean isDefault) {
        return row(accountId, customerId, label, last4, balance, "CNY", status, isDefault);
    }

    /** 一行包含显式币种的 {@code customer_account} SQL 字面量（仅测试使用）。 */
    static String row(String accountId, String customerId, String label, String last4,
                      String balance, String currency, String status, boolean isDefault) {
        return "('" + accountId + "', '" + customerId + "', 'DEBIT_CARD', '" + label + "', '" + last4 + "', "
                + new BigDecimal(balance).toPlainString() + ", '" + currency + "', '" + status + "', " + (isDefault ? 1 : 0) + ")";
    }

    /** 让 {@link AccountTruthProvider} 指向该库。 */
    static void install(Path file) {
        System.setProperty(AccountTruthProvider.DB_PROPERTY, file.toAbsolutePath().toString());
    }

    /** 直接改库（例如停用默认账户），用于构造失败场景。 */
    static void execute(Path file, String sql) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file);
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /** 从库读回可用余额（两位小数字符串），作为断言期望值。 */
    static String balance(Path file) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file);
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT balance FROM customer_account WHERE status = 'ACTIVE' ORDER BY is_default DESC LIMIT 1")) {
            if (!rows.next()) {
                throw new IllegalStateException("ACCOUNT_TEST_SEED_MISSING");
            }
            return rows.getBigDecimal(1).setScale(2, RoundingMode.HALF_UP).toPlainString();
        }
    }

    /** 清掉 provider 配置，避免跨用例串库。 */
    static void clear() {
        System.clearProperty(AccountTruthProvider.DB_PROPERTY);
        System.clearProperty(AccountTruthProvider.CUSTOMER_PROPERTY);
        System.clearProperty(AccountTruthProvider.DEFAULT_ACCOUNT_PROPERTY);
        System.clearProperty(AccountTruthProvider.DEMO_IDENTITY_PROPERTY);
    }
}
