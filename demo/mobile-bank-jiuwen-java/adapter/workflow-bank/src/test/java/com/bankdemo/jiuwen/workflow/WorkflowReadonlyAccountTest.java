package com.bankdemo.jiuwen.workflow;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class WorkflowReadonlyAccountTest {
    @TempDir Path temp;

    @Test
    void formatterPreservesTheSameScopedToolResultAndItsFailure() throws Exception {
        Path db = temp.resolve("account.db");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE customer_account (account_id TEXT, customer_id TEXT, account_type TEXT, "
                    + "account_label TEXT, account_last4 TEXT, balance NUMERIC, currency TEXT, status TEXT, is_default INTEGER)");
            statement.execute("INSERT INTO customer_account VALUES "
                    + "('ACC_SHEN_01','test-owner','DEBIT_CARD','masked 1234','1234',31.20,'CNY','ACTIVE',1),"
                    + "('OTHER_1234','other-owner','DEBIT_CARD','foreign label 1234','4321',999.99,'CNY','ACTIVE',1)");
        }
        String previousDb = System.setProperty(AccountTruthProvider.DB_PROPERTY, db.toString());
        String previousCustomer = System.setProperty(AccountTruthProvider.CUSTOMER_PROPERTY, "test-owner");
        try {
            var tool = BankWorkflowBalanceTool.execute(Map.of("account", "当前账户"));
            var format = new BankWorkflowComponents("format_balance");
            assertThat(format.invoke(Map.of("result", Map.of("errCode", 0, "data", tool)), (com.openjiuwen.core.session.NodeSessionApi) null, null))
                    .isEqualTo(Map.of("errCode", 0, "data", Map.of("status", "COMPLETED", "sourceTool", "query_balance",
                            "account", "masked 1234", "balance", "31.20", "currency", "CNY",
                            "message", "您的账户综合信息：\n\n【账户余额】\n- 账户：masked 1234\n- 可用余额：31.20元\n- 币种：CNY")));
            for (String selector : new String[]{"ACC_SHEN_01", "masked 1234", "1234", "尾号 1234"}) {
                assertThat(BankWorkflowBalanceTool.execute(Map.of("account", selector)))
                        .containsEntry("accountId", "ACC_SHEN_01").containsEntry("balance", "31.20");
            }
            for (String selector : new String[]{"OTHER_1234", "foreign label 1234", "12345", "4321"}) {
                assertThat(BankWorkflowBalanceTool.execute(Map.of("account", selector)))
                        .containsEntry("status", "FAILED").containsEntry("errorCode", AccountTruthProvider.CODE_NO_ACCOUNT)
                        .doesNotContainKeys("accountId", "balance");
            }
            System.setProperty(AccountTruthProvider.CUSTOMER_PROPERTY, "missing-owner");
            var failed = BankWorkflowBalanceTool.execute(Map.of("account", "当前账户"));
            assertThat(failed.get("status")).isEqualTo("FAILED");
            var failure = (Map<?, ?>) format.invoke(Map.of("result", failed), (com.openjiuwen.core.session.NodeSessionApi) null, null);
            assertThat(failure.get("errCode")).isEqualTo(0);
            var details = (Map<?, ?>) failure.get("data");
            assertThat(details.get("status")).isEqualTo("FAILED");
            assertThat(details.get("sourceTool")).isEqualTo("query_balance");
            assertThat(details.get("errorCode")).isEqualTo(failed.get("errorCode"));
            assertThat(details.get("message")).isEqualTo(failed.get("message"));
            assertThat(details.containsKey("balance")).isFalse();
        } finally {
            restore(AccountTruthProvider.CUSTOMER_PROPERTY, previousCustomer);
            restore(AccountTruthProvider.DB_PROPERTY, previousDb);
        }
    }

    @Test
    void bindsTheExactFileAndRejectsWrites() throws Exception {
        for (String filename : new String[]{"account", "account#main.db", "account%23main.db"}) {
            Path db = temp.resolve(filename);
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                 var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE file_identity (name TEXT)");
                try (var insert = connection.prepareStatement("INSERT INTO file_identity VALUES (?)")) {
                    insert.setString(1, filename);
                    insert.executeUpdate();
                }
            }
        }

        for (String filename : new String[]{"account#main.db", "account%23main.db"}) {
            try (var connection = AccountTruthProvider.openReadOnly(temp.resolve(filename).toString());
                 var statement = connection.createStatement();
                 var result = statement.executeQuery("SELECT name FROM file_identity")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString(1)).isEqualTo(filename);
                assertThatThrownBy(() -> statement.executeUpdate("DELETE FROM file_identity"))
                        .isInstanceOf(java.sql.SQLException.class)
                        .hasMessageContaining("SQLITE_READONLY");
            }
        }
    }

    @Test
    void verifiesIndependentTotalForTheSelectedAccountAndCarriesItToTheCard() throws Exception {
        Path db = fixtureAccountDb();
        String previousDb = System.setProperty(AccountTruthProvider.DB_PROPERTY, db.toString());
        String previousCustomer = System.setProperty(AccountTruthProvider.CUSTOMER_PROPERTY, "test-owner");
        try {
            var fixture = expectation(db, "81.25", "31.20", "masked 1234", "CNY");
            var tool = BankWorkflowBalanceTool.execute(Map.of("account", "当前账户"), fixture);
            assertThat(tool).containsEntry("totalBalance", "81.25").containsEntry("balance", "31.20")
                    .containsEntry("accountId", "ACC_SHEN_01").containsEntry("customerId", "test-owner");
            Object formatted = new BankWorkflowComponents("format_balance").invoke(Map.of("result", tool), (com.openjiuwen.core.session.NodeSessionApi) null, null);
            assertThat(WorkflowReadonlyCards.from(BankWorkflowPlans.BALANCE, Map.of("result", formatted)))
                    .containsExactly(Map.of("kind", "account", "title", "masked 1234", "account",
                            Map.of("accountLabel", "masked 1234", "currency", "CNY", "available", "31.20", "total", "81.25")));

            var historical = BankWorkflowBalanceTool.execute(Map.of("account", "当前账户"));
            assertThat(historical).containsEntry("balance", "31.20").doesNotContainKey("totalBalance");
        } finally {
            restore(AccountTruthProvider.CUSTOMER_PROPERTY, previousCustomer);
            restore(AccountTruthProvider.DB_PROPERTY, previousDb);
        }
    }

    @Test
    void failsClosedForWrongFactsOrASeparateCustomersTotal() throws Exception {
        Path db = fixtureAccountDb();
        String previousDb = System.setProperty(AccountTruthProvider.DB_PROPERTY, db.toString());
        String previousCustomer = System.setProperty(AccountTruthProvider.CUSTOMER_PROPERTY, "test-owner");
        try {
            var correct = expectation(db, "81.25", "31.20", "masked 1234", "CNY");
            var wrong = java.util.List.of(expectation(db, "81.26", "31.20", "masked 1234", "CNY"),
                    expectation(db, "81.25", "31.21", "masked 1234", "CNY"),
                    expectation(db, "81.25", "31.20", "wrong", "CNY"),
                    expectation(db, "81.25", "31.20", "masked 1234", "USD"));
            for (var fixture : wrong) {
                assertMismatch(BankWorkflowBalanceTool.execute(Map.of("account", "当前账户"), fixture));
            }
            assertMismatch(BankWorkflowBalanceTool.execute(Map.of("account", "ANOTHER"), correct));
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                 var statement = connection.createStatement()) {
                statement.executeUpdate("DELETE FROM p10_fixture_account_total WHERE customer_id = 'test-owner'");
            }
            assertMismatch(BankWorkflowBalanceTool.execute(Map.of("account", "当前账户"), correct));
        } finally {
            restore(AccountTruthProvider.CUSTOMER_PROPERTY, previousCustomer);
            restore(AccountTruthProvider.DB_PROPERTY, previousDb);
        }
    }

    private Path fixtureAccountDb() throws Exception {
        Path db = temp.resolve("fixture-account.db");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE customer_account (account_id TEXT, customer_id TEXT, account_type TEXT, "
                    + "account_label TEXT, account_last4 TEXT, balance NUMERIC, currency TEXT, status TEXT, is_default INTEGER)");
            statement.execute("INSERT INTO customer_account VALUES "
                    + "('ACC_SHEN_01','test-owner','DEBIT_CARD','masked 1234','1234',31.20,'CNY','ACTIVE',1),"
                    + "('ANOTHER','test-owner','DEBIT_CARD','masked 1234','4321',31.20,'CNY','ACTIVE',0)");
            statement.execute("CREATE TABLE p10_fixture_account_total (customer_id TEXT NOT NULL, account_id TEXT NOT NULL, "
                    + "total_balance TEXT NOT NULL, PRIMARY KEY (customer_id, account_id))");
            statement.execute("INSERT INTO p10_fixture_account_total VALUES "
                    + "('test-owner','ACC_SHEN_01','81.25'),('other-owner','ACC_SHEN_01','999.99'),"
                    + "('other-owner','ANOTHER','81.25')");
        }
        return db.toRealPath();
    }

    private static P10FixtureSeam.AccountExpectation expectation(Path db, String total, String available,
                                                                  String label, String currency) {
        return new P10FixtureSeam.AccountExpectation(db, new BigDecimal(total), new BigDecimal(available), label, currency);
    }

    private static void assertMismatch(Map<String, Object> tool) {
        assertThat(tool).containsEntry("status", "FAILED")
                .containsEntry("errorCode", AccountTruthProvider.CODE_FIXTURE_MISMATCH).doesNotContainKey("totalBalance");
        Object formatted = new BankWorkflowComponents("format_balance").invoke(Map.of("result", tool), (com.openjiuwen.core.session.NodeSessionApi) null, null);
        assertThat(WorkflowReadonlyCards.from(BankWorkflowPlans.BALANCE, Map.of("result", formatted))).isEmpty();
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }
}
