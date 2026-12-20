package com.mobileagent.app.bank;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.banking.AccountSourceUnavailableException;
import com.mobileagent.app.mock.AccountTruthFixture;
import com.mobileagent.app.mock.AccountTruthProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 账户列表契约：客户隔离、后端汇总、不可达与无账户的区分。 */
class AccountListServiceTest {

    @TempDir
    Path tempDir;

    private String previousProperty;

    @BeforeEach
    void rememberProperty() {
        previousProperty = System.getProperty(AccountTruthProvider.DB_PROPERTY);
        System.clearProperty(AccountTruthProvider.DB_PROPERTY);
    }

    @AfterEach
    void restoreProperty() {
        if (previousProperty == null) {
            System.clearProperty(AccountTruthProvider.DB_PROPERTY);
        } else {
            System.setProperty(AccountTruthProvider.DB_PROPERTY, previousProperty);
        }
    }

    @Test
    void listsOnlyCurrentCustomerAccountsAndComputesTotalOnBackend() throws Exception {
        AccountTruthFixture.configure(AccountTruthFixture.create(tempDir));

        AccountListService.AccountListResponse response = new AccountListService(AccountTruthFixture.SHEN).list();

        assertThat(response.contractVersion()).isEqualTo("account-list/v1");
        assertThat(response.customerId()).isEqualTo(AccountTruthFixture.SHEN);
        assertThat(response.scope()).isEqualTo("ALL_ACTIVE_ACCOUNTS");
        assertThat(response.currency()).isEqualTo("CNY");
        assertThat(response.asOf()).isNotBlank();
        assertThat(response.accounts())
                .extracting(AccountListService.AccountItem::accountId)
                .containsExactly("ACC_SHEN_01", "ACC_SHEN_02");
        assertThat(response.accounts().get(0).isDefault()).isTrue();
        assertThat(response.accounts().get(0).availableBalance())
                .isEqualByComparingTo(new BigDecimal("85300.50"));
        assertThat(response.summary().accountCount()).isEqualTo(2);
        assertThat(response.summary().availableTotal())
                .isEqualByComparingTo(new BigDecimal("285300.50"));
        assertThat(response.summary().computedBy()).isEqualTo("backend");
        assertThat(response.unsupported())
                .extracting(AccountListService.Unsupported::field)
                .containsExactly("holdings", "frozenAmount", "totalAssets");
        assertThat(response.unsupported())
                .allMatch(item -> "NOT_CONNECTED".equals(item.status()));

        System.out.println("[verified] GET /api/bank/accounts JSON: "
                + new ObjectMapper().writeValueAsString(response));
    }

    @Test
    void moneyFieldsAreSerializedAsDecimalStrings() throws Exception {
        AccountTruthFixture.configure(AccountTruthFixture.create(tempDir));

        String json = new ObjectMapper().writeValueAsString(new AccountListService(AccountTruthFixture.SHEN).list());
        System.out.println("[verified] decimal string money JSON: " + json);

        assertThat(json)
                .contains("\"availableBalance\":\"85300.50\"")
                .as("整数金额也必须补齐两位小数")
                .contains("\"availableBalance\":\"200000.00\"")
                .contains("\"availableTotal\":\"285300.50\"")
                .as("不得退化为 JSON number")
                .doesNotContain("\"availableBalance\":85300.5")
                .doesNotContain("\"availableTotal\":285300.5");
    }

    @Test
    void otherCustomerAccountsAreNeverMixedIn() throws Exception {
        AccountTruthFixture.configure(AccountTruthFixture.create(tempDir));

        AccountListService.AccountListResponse response = new AccountListService(AccountTruthFixture.HUANG).list();

        assertThat(response.customerId()).isEqualTo(AccountTruthFixture.HUANG);
        assertThat(response.accounts())
                .extracting(AccountListService.AccountItem::accountId)
                .containsExactly("ACC_HUANG_01", "ACC_HUANG_02");
        assertThat(response.summary().availableTotal())
                .isEqualByComparingTo(new BigDecimal("1550000.00"));
    }

    @Test
    void unreachableDataSourceFailsInsteadOfReturningEmptyList() {
        System.setProperty(AccountTruthProvider.DB_PROPERTY,
                tempDir.resolve("missing.db").toAbsolutePath().toString());

        assertThatThrownBy(() -> new AccountListService(AccountTruthFixture.SHEN).list())
                .isInstanceOf(AccountSourceUnavailableException.class)
                .hasMessageContaining("账户数据源不可达");
    }

    @Test
    void reachableCustomerWithoutAccountsReturnsEmptyListWithZeroTotal() throws Exception {
        Path db = AccountTruthFixture.create(tempDir);
        AccountTruthFixture.deleteCustomer(db, AccountTruthFixture.SHEN);
        AccountTruthFixture.configure(db);

        AccountListService.AccountListResponse response = new AccountListService(AccountTruthFixture.SHEN).list();

        assertThat(response.accounts()).isEmpty();
        assertThat(response.summary().accountCount()).isZero();
        assertThat(response.summary().availableTotal()).isEqualByComparingTo(new BigDecimal("0.00"));
        assertThat(new ObjectMapper().writeValueAsString(response)).contains("\"availableTotal\":\"0.00\"");
        assertThat(response.summary().computedBy()).isEqualTo("backend");
        assertThat(response.currency()).isEqualTo("CNY");
        assertThat(response.unsupported()).hasSize(3);
        assertThat(response.unsupported())
                .extracting(AccountListService.Unsupported::field)
                .doesNotContain("availableBalance");
    }

    @Test
    void mixedCurrencyListKeepsAllAccountsButTotalOnlySumsResponseCurrency() throws Exception {
        Path db = AccountTruthFixture.create(tempDir);
        execute(db, "INSERT INTO customer_account VALUES"
                + " ('ACC_SHEN_03','沈砚','WALLET','尾号****0001 外币户','0001',999.99,'USD','ACTIVE',0)");
        AccountTruthFixture.configure(db);

        AccountListService.AccountListResponse response = new AccountListService(AccountTruthFixture.SHEN).list();

        assertThat(response.currency()).isEqualTo("CNY");
        assertThat(response.accounts()).hasSize(3);
        assertThat(response.summary().accountCount())
                .as("v1 的 accountCount 保持列表长度，不是「合计纳入数」")
                .isEqualTo(3);
        assertThat(response.summary().availableTotal())
                .as("USD 账户不得计入 CNY 合计")
                .isEqualByComparingTo(new BigDecimal("285300.50"));
        assertThat(response.accounts())
                .filteredOn(account -> "USD".equals(account.currency()))
                .extracting(AccountListService.AccountItem::availableBalance)
                .containsExactly(new BigDecimal("999.99"));
    }

    @Test
    void amountsAreQuantizedPerRowBeforeSummation() throws Exception {
        Path db = AccountTruthFixture.create(tempDir);
        execute(db, "DELETE FROM customer_account WHERE customer_id = '沈砚'");
        execute(db, "INSERT INTO customer_account VALUES"
                + " ('ACC_SHEN_01','沈砚','DEBIT_CARD','尾号****1111','1111',1.004,'CNY','ACTIVE',1)");
        execute(db, "INSERT INTO customer_account VALUES"
                + " ('ACC_SHEN_02','沈砚','WALLET','尾号****2222','2222',2.004,'CNY','ACTIVE',0)");
        AccountTruthFixture.configure(db);

        AccountListService.AccountListResponse response = new AccountListService(AccountTruthFixture.SHEN).list();

        // 逐行 HALF_UP(2) → 1.00 + 2.00 = 3.00；若先合计再量化会得到 3.01。
        assertThat(response.summary().availableTotal()).isEqualByComparingTo(new BigDecimal("3.00"));
        assertThat(new ObjectMapper().writeValueAsString(response)).contains("\"availableTotal\":\"3.00\"");
    }

    @Test
    void disabledDefaultAccountKeepsOneConsistentAccountAcrossListAndBalanceTool() throws Exception {
        Path db = AccountTruthFixture.create(tempDir);
        AccountTruthFixture.updateStatus(db, "ACC_SHEN_01", "DISABLED");
        AccountTruthFixture.configure(db);

        AccountListService.AccountListResponse response = new AccountListService(AccountTruthFixture.SHEN).list();
        AccountTruthProvider.AccountFacts facts = AccountTruthProvider.current(AccountTruthFixture.SHEN);

        assertThat(response.accounts())
                .extracting(AccountListService.AccountItem::accountId)
                .containsExactly("ACC_SHEN_02");
        assertThat(response.accounts().get(0).isDefault())
                .as("isDefault 反映表内真实标记；UI 以账户 ID 兜底选同一条")
                .isFalse();
        assertThat(facts.accountId()).isEqualTo("ACC_SHEN_02");
        assertThat(response.accounts().get(0).availableBalance()).isEqualByComparingTo(facts.availableBalance());
        assertThat(response.summary().availableTotal()).isEqualByComparingTo(new BigDecimal("200000.00"));
    }

    private static void execute(Path db, String sql) throws Exception {
        try (java.sql.Connection connection = java.sql.DriverManager.getConnection(
                "jdbc:sqlite:" + db.toAbsolutePath());
             java.sql.Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

}
