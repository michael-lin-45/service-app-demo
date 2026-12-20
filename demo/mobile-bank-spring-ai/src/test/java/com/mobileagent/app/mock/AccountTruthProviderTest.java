package com.mobileagent.app.mock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** 账户真源：客户隔离、默认账户缺失/停用、不可达、只读写入必须失败。 */
class AccountTruthProviderTest {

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
    void customerIsolationMatchesCustomerAndAccountTogether() throws Exception {
        Path db = AccountTruthFixture.create(tempDir);
        AccountTruthFixture.configure(db);

        assertThat(AccountTruthProvider.forAccount(AccountTruthFixture.SHEN, "ACC_HUANG_01"))
                .as("沈砚不得查到黄志强的账户")
                .isNull();
        assertThat(AccountTruthProvider.forAccount(AccountTruthFixture.HUANG, "ACC_HUANG_01"))
                .as("黄志强的账户必须能查到")
                .isNotNull()
                .extracting(AccountTruthProvider.AccountFacts::availableBalance)
                .isEqualTo(new BigDecimal("350000.0"));
    }

    @Test
    void disabledDefaultAccountDoesNotFallBackAcrossCustomers() throws Exception {
        Path db = AccountTruthFixture.create(tempDir);
        AccountTruthFixture.updateStatus(db, "ACC_SHEN_01", "DISABLED");
        AccountTruthFixture.configure(db);

        AccountTruthProvider.AccountFacts facts = AccountTruthProvider.current(AccountTruthFixture.SHEN);
        assertThat(facts).as("停用默认账户后应落到同客户 ACC_SHEN_02").isNotNull();
        assertThat(facts.accountId()).isEqualTo("ACC_SHEN_02");
        assertThat(facts.availableBalance()).isEqualTo(new BigDecimal("200000.0"));

        assertLegacySqlWouldPick("ACC_HUANG_01", db);
    }

    @Test
    void missingDefaultAccountDoesNotFallBackAcrossCustomers() throws Exception {
        Path db = AccountTruthFixture.create(tempDir);
        AccountTruthFixture.deleteAccount(db, "ACC_SHEN_01");
        AccountTruthFixture.configure(db);

        AccountTruthProvider.AccountFacts facts = AccountTruthProvider.current(AccountTruthFixture.SHEN);
        assertThat(facts).as("缺失默认账户后应落到同客户 ACC_SHEN_02").isNotNull();
        assertThat(facts.accountId()).isEqualTo("ACC_SHEN_02");

        assertLegacySqlWouldPick("ACC_HUANG_01", db);
    }

    @Test
    void unreachableDataSourceIsUnavailableNotFake() {
        System.setProperty(AccountTruthProvider.DB_PROPERTY, tempDir.resolve("missing.db").toAbsolutePath().toString());

        assertThat(AccountTruthProvider.current(AccountTruthFixture.SHEN)).isNull();
        AccountTruthProvider.ResolvedLocation location = AccountTruthProvider.resolveLocation();
        assertThat(location.available()).isFalse();
        assertThat(location.source()).isEqualTo(AccountTruthProvider.PathSource.NONE);
        assertThat(location.path()).isNull();
        assertThat(location.sha256()).isEqualTo("-");
    }

    @Test
    void configuredLocationReportsAbsolutePathAndSha256() throws Exception {
        Path db = AccountTruthFixture.create(tempDir);
        AccountTruthFixture.configure(db);

        AccountTruthProvider.ResolvedLocation location = AccountTruthProvider.resolveLocation();
        assertThat(location.available()).isTrue();
        assertThat(location.source()).isEqualTo(AccountTruthProvider.PathSource.CONFIGURED);
        assertThat(location.path()).isAbsolute();
        assertThat(location.sha256()).hasSize(64).matches("[0-9a-f]{64}");
        System.out.println("[verified] configured location: db=" + location.path()
                + " sha256=" + location.sha256() + " source=" + location.source());
    }

    @Test
    void blankCustomerIdentityIsUnavailable() throws Exception {
        Path db = AccountTruthFixture.create(tempDir);
        AccountTruthFixture.configure(db);

        assertThat(AccountTruthProvider.current("")).isNull();
        assertThat(AccountTruthProvider.current(null)).isNull();
    }

    @Test
    void readOnlyConnectionRejectsWrites() throws Exception {
        Path db = AccountTruthFixture.create(tempDir);

        Throwable failure = catchThrowable(() -> {
            try (Connection connection = AccountTruthProvider.openReadOnly(db)) {
                connection.createStatement().execute(
                        "INSERT INTO customer_account VALUES ('ACC_X','沈砚','X','X','X',1,'CNY','ACTIVE',0)");
            }
        });

        assertThat(failure)
                .as("文件级只读打开后写入必须失败")
                .isInstanceOf(SQLException.class);
        assertThat(failure.getMessage())
                .as("必须是 SQLITE_READONLY，而不是打开阶段的 SQLITE_MISUSE")
                .containsIgnoringCase("readonly");
        System.out.println("[verified] readonly write rejected: " + failure.getClass().getName()
                + ": " + failure.getMessage());
    }

    @Test
    void readOnlyConnectionKeepsRowCount() throws Exception {
        Path db = AccountTruthFixture.create(tempDir);
        try (Connection connection = AccountTruthProvider.openReadOnly(db);
             PreparedStatement query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM customer_account WHERE customer_id = ?")) {
            query.setString(1, AccountTruthFixture.SHEN);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                assertThat(rows.getInt(1)).isEqualTo(2);
            }
        }
    }


    @Test
    void explicitRelativePathIsRejectedAndNeverFallsBackToAutoDiscovery() {
        // 显式配置即便能在 cwd 下拼出同名文件，也必须以 NONE 处理：
        // 否则换一个工作目录就会静默读到另一份同构库。
        AccountTruthProvider.configure("scripts/wealth/db/customer_risk.db",
                AccountTruthProvider.ORIGIN_COMMAND_LINE);
        try {
            AccountTruthProvider.ResolvedLocation location = AccountTruthProvider.resolveLocation();
            assertThat(location.available()).isFalse();
            assertThat(location.source()).isEqualTo(AccountTruthProvider.PathSource.NONE);
            assertThat(location.origin()).isEqualTo(AccountTruthProvider.ORIGIN_COMMAND_LINE);
            assertThat(location.path()).isNull();
            assertThat(AccountTruthProvider.current(AccountTruthFixture.SHEN)).isNull();
        } finally {
            AccountTruthProvider.configure(null, null);
        }
    }

    @Test
    void driveRelativeAndRootRelativePathsAreRejectedToo() {
        for (String invalid : new String[]{"C:customer_risk.db", "\\customer_risk.db", "..\\db\\customer_risk.db"}) {
            AccountTruthProvider.configure(invalid, AccountTruthProvider.ORIGIN_ENVIRONMENT_VARIABLE);
            AccountTruthProvider.ResolvedLocation location = AccountTruthProvider.resolveLocation();
            assertThat(location.source())
                    .as("显式配置 %s 必须判 NONE，不得按 cwd 变换", invalid)
                    .isEqualTo(AccountTruthProvider.PathSource.NONE);
            assertThat(location.origin()).isEqualTo(AccountTruthProvider.ORIGIN_ENVIRONMENT_VARIABLE);
        }
        AccountTruthProvider.configure(null, null);
    }

    @Test
    void explicitAbsolutePathDoesNotMoveWhenWorkingDirectoryChanges() throws Exception {
        Path db = AccountTruthFixture.create(tempDir);
        AccountTruthProvider.configure(db.toString(), AccountTruthProvider.ORIGIN_COMMAND_LINE);
        String originalUserDir = System.getProperty("user.dir");
        try {
            String shaBefore = AccountTruthProvider.resolveLocation().sha256();
            System.setProperty("user.dir", tempDir.toAbsolutePath().toString());
            AccountTruthProvider.ResolvedLocation after = AccountTruthProvider.resolveLocation();
            assertThat(after.path()).isEqualTo(db.toAbsolutePath().normalize());
            assertThat(after.sha256()).isEqualTo(shaBefore);
            assertThat(after.source()).isEqualTo(AccountTruthProvider.PathSource.CONFIGURED);
            assertThat(after.origin()).isEqualTo(AccountTruthProvider.ORIGIN_COMMAND_LINE);
        } finally {
            System.setProperty("user.dir", originalUserDir);
            AccountTruthProvider.configure(null, null);
        }
    }

    /**
     * 对照组：照旧口径（只有 status + 排序、没有客户条件）会选到谁。
     * 把结果打印出来，作为「跨客户回退」隔离前的证据。
     */
    private void assertLegacySqlWouldPick(String expectedAccountId, Path db) throws Exception {
        String legacySql = "SELECT account_id FROM customer_account"
                + " WHERE status = 'ACTIVE'"
                + " ORDER BY CASE WHEN account_id = ? THEN 0 ELSE 1 END, is_default DESC, account_id"
                + " LIMIT 1";
        try (Connection connection = AccountTruthProvider.openReadOnly(db);
             PreparedStatement query = connection.prepareStatement(legacySql)) {
            query.setString(1, AccountTruthProvider.DEMO_DEFAULT_ACCOUNT_ID);
            try (ResultSet rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                String legacyPicked = rows.getString("account_id");
                System.out.println("[verified] legacy SQL (no customer filter) would pick: " + legacyPicked);
                assertThat(legacyPicked).isEqualTo(expectedAccountId);
            }
        }
    }
}
