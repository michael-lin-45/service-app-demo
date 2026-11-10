package com.mobileagent.app.mock;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/**
 * 测试用 account 库夹具：在临时目录建一份与真库同构的 {@code customer_account}，
 * 种子包含两个客户（沈砚、黄志强）各两个账户，用于验证客户隔离与不跨客户回退。
 */
public final class AccountTruthFixture {

    public static final String SHEN = "沈砚";
    public static final String HUANG = "黄志强";

    private AccountTruthFixture() { }

    /** 建库并播种 4 个 ACTIVE 账户（两个客户各 2 个，各 1 个默认）。 */
    public static Path create(Path parent) throws Exception {
        Path db = parent.resolve("customer_risk.db");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE customer_account ("
                    + "account_id TEXT PRIMARY KEY, customer_id TEXT NOT NULL, account_type TEXT,"
                    + "account_label TEXT, account_last4 TEXT, balance REAL, currency TEXT,"
                    + "status TEXT NOT NULL, is_default INTEGER NOT NULL)");
            insert(statement, "ACC_SHEN_01", SHEN, "DEBIT_CARD", "尾号****1234 储蓄卡", "1234", 85300.50, "CNY", "ACTIVE", 1);
            insert(statement, "ACC_SHEN_02", SHEN, "WALLET", "尾号****5678 零钱包", "5678", 200000.00, "CNY", "ACTIVE", 0);
            insert(statement, "ACC_HUANG_01", HUANG, "DEBIT_CARD", "尾号****9999 储蓄卡", "9999", 350000.00, "CNY", "ACTIVE", 1);
            insert(statement, "ACC_HUANG_02", HUANG, "DEBIT_CARD", "尾号****8888 储蓄卡", "8888", 1200000.00, "CNY", "ACTIVE", 0);
        }
        return db.toAbsolutePath();
    }

    /** 修改指定账户状态（如置为 DISABLED），模拟默认账户停用。 */
    public static void updateStatus(Path db, String accountId, String status) throws Exception {
        execute(db, "UPDATE customer_account SET status = '" + status + "' WHERE account_id = '" + accountId + "'");
    }

    /** 删除单个账户，模拟默认账户缺失。 */
    public static void deleteAccount(Path db, String accountId) throws Exception {
        execute(db, "DELETE FROM customer_account WHERE account_id = '" + accountId + "'");
    }

    /** 删除某客户的全部账户，模拟「库可达但该客户确实没有 ACTIVE 账户」。 */
    public static void deleteCustomer(Path db, String customerId) throws Exception {
        execute(db, "DELETE FROM customer_account WHERE customer_id = '" + customerId + "'");
    }

    /** 把系统属性指向夹具库（调用方负责保存/恢复原值）。 */
    public static void configure(Path db) {
        System.setProperty(AccountTruthProvider.DB_PROPERTY, db.toAbsolutePath().toString());
    }

    private static void insert(Statement statement, String accountId, String customerId, String type, String label,
                               String last4, double balance, String currency, String status, int isDefault)
            throws Exception {
        statement.execute(String.format(
                "INSERT INTO customer_account VALUES ('%s','%s','%s','%s','%s',%s,'%s','%s',%d)",
                accountId, customerId, type, label, last4, balance, currency, status, isDefault));
    }

    private static void execute(Path db, String sql) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
