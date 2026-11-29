package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class P10FixtureCatalogTest {
    private static final Clock NOW = Clock.fixed(Instant.parse("2026-11-10T00:00:00Z"), ZoneOffset.UTC);
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path temp;

    @Test
    void returnsAllReadOnlyProductsAndOnlyTheBoundCustomersAssessment() throws Exception {
        withDb("稳健", "2027-01-01T00:00:00", fixture -> {
            var card = JSON.valueToTree(P10FixtureCatalog.read(fixture, NOW, false).get(0));
            assertThat(card.path("risk").path("level").asText()).isEqualTo("R2");
            assertThat(card.path("risk").path("status").asText()).isEqualTo("valid");
            assertThat(card.path("risk").has("assessmentNote")).isTrue();
            assertThat(card.path("risk").path("assessmentNote").isNull()).isTrue();
            assertThat(card.path("risk").path("assessmentNoteStatus").asText()).isEqualTo("not_provided");
            assertThat(card.path("subtitle").asText()).isEqualTo("当前风险评级：R2");
            var rows = card.path("products");
            assertThat(rows.size()).isEqualTo(3);
            for (int index = 0; index < rows.size(); index++) {
                assertThat(rows.get(index).path("code").asText()).isEqualTo("P-00" + (index + 1));
                assertThat(rows.get(index).path("buyEnabled").asBoolean()).isFalse();
            }
            assertThat(rows.get(2).path("riskLevel").asText()).isEqualTo("R3");
        });
    }

    @Test
    void missingOrExpiredAssessmentKeepsCatalogAndLeavesRiskUnavailable() throws Exception {
        withDb(null, null, this::assertUnavailable);
        withDb("稳健", "2026-11-10T00:00:00", this::assertUnavailable);
    }

    @Test
    void refusesWrongAccountOrRiskInsteadOfUsingFixtureRiskAsTheAnswer() throws Exception {
        withDb("平衡", "2027-01-01T00:00:00", fixture -> {
            assertThatThrownBy(() -> P10FixtureCatalog.read(fixture, NOW, false))
                    .hasMessage("P10_CATALOG_RISK_MISMATCH");
            System.setProperty(AccountTruthProvider.CUSTOMER_PROPERTY, "no-account");
            assertThatThrownBy(() -> P10FixtureCatalog.read(fixture, NOW, false))
                    .hasMessage("P10_CATALOG_ACCOUNT_MISMATCH");
        });
    }

    @Test
    void exactCommandsAreSeparateFromRecommendationAndFixtureModeIsRequired() {
        assertThat(P10FixtureCatalog.matches("查看全部理财产品")).isTrue();
        assertThat(P10FixtureCatalog.matches("View all wealth products")).isTrue();
        assertThat(P10FixtureCatalog.matches("看看有什么理财产品")).isFalse();
        assertThat(P10FixtureCatalog.matches("查看全部理财产品 ")).isFalse();
        assertThatThrownBy(() -> P10FixtureCatalog.read(null, NOW, false)).hasMessage("OUT_OF_SCOPE");
        assertThatThrownBy(() -> P10FixtureCatalog.read(new P10FixtureSeam("R2", List.of()), NOW, false))
                .hasMessage("OUT_OF_SCOPE");
    }

    @Test
    void rejectsTheSameDatabaseAfterItsBytesDriftOrItDevelopsSidecars() throws Exception {
        withDb("稳健", "2027-01-01T00:00:00", fixture -> {
            Path db = fixture.catalog().database();
            Path journal = Path.of(db + "-journal");
            try {
                Files.createFile(journal);
                assertThatThrownBy(() -> P10FixtureCatalog.read(fixture, NOW, false))
                        .hasMessage("P10_CATALOG_DB_BINDING_INVALID");
                Files.delete(journal);
                try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                     var statement = connection.createStatement()) {
                    statement.execute("CREATE TABLE changed_after_launch (value TEXT)");
                }
                assertThatThrownBy(() -> P10FixtureCatalog.read(fixture, NOW, false))
                        .hasMessage("P10_CATALOG_DB_BINDING_INVALID");
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        });
    }

    private void assertUnavailable(P10FixtureSeam fixture) {
        var card = JSON.valueToTree(P10FixtureCatalog.read(fixture, NOW, true).get(0));
        assertThat(card.path("products").size()).isEqualTo(3);
        assertThat(card.path("risk").path("level").isNull()).isTrue();
        assertThat(card.path("risk").path("assessmentNote").isNull()).isTrue();
        assertThat(card.path("risk").path("status").asText()).isEqualTo("unavailable");
        assertThat(card.path("subtitle").asText()).isEqualTo("Current risk rating is unavailable");
    }

    private void withDb(String level, String expiry, java.util.function.Consumer<P10FixtureSeam> test) throws Exception {
        Path db = java.nio.file.Files.createTempFile(temp, "catalog-", ".db").toRealPath();
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE customer_account (account_id TEXT, customer_id TEXT, account_type TEXT, "
                    + "account_label TEXT, account_last4 TEXT, balance NUMERIC, currency TEXT, status TEXT, is_default INTEGER)");
            statement.execute("INSERT INTO customer_account VALUES "
                    + "('ACC_SHEN_01','bound-customer','DEBIT_CARD','label','1234',100,'CNY','ACTIVE',1)");
            statement.execute("CREATE TABLE p10_fixture_account_total (customer_id TEXT, account_id TEXT, "
                    + "total_balance TEXT, PRIMARY KEY (customer_id, account_id))");
            statement.execute("INSERT INTO p10_fixture_account_total VALUES ('bound-customer','ACC_SHEN_01','110.00')");
            statement.execute("CREATE TABLE customer_risk_assessment (customer_id TEXT PRIMARY KEY, risk_level TEXT, "
                    + "assessment_status TEXT, expires_at TEXT)");
            statement.execute("INSERT INTO customer_risk_assessment VALUES ('other-customer','稳健','valid','2028-01-01T00:00:00')");
            if (level != null) {
                try (var insert = connection.prepareStatement(
                        "INSERT INTO customer_risk_assessment VALUES ('bound-customer',?,'valid',?)")) {
                    insert.setString(1, level);
                    insert.setString(2, expiry);
                    insert.executeUpdate();
                }
            }
        }
        String previousDb = System.setProperty(AccountTruthProvider.DB_PROPERTY, db.toString());
        String previousCustomer = System.setProperty(AccountTruthProvider.CUSTOMER_PROPERTY, "bound-customer");
        try {
            var products = List.<Map<String, Object>>of(product("P-001", "R2"), product("P-002", "R1"), product("P-003", "R3"));
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(db)));
            var account = new P10FixtureSeam.AccountExpectation(db, new BigDecimal("110.00"), new BigDecimal("100.00"), "label", "CNY");
            test.accept(new P10FixtureSeam("R2", products, account, new P10FixtureSeam.CatalogBinding(db, digest)));
        } finally {
            restore(AccountTruthProvider.CUSTOMER_PROPERTY, previousCustomer);
            restore(AccountTruthProvider.DB_PROPERTY, previousDb);
        }
    }

    private static Map<String, Object> product(String code, String risk) {
        return Map.of("code", code, "product", code, "risk", risk, "minAmount", "10.00",
                "currency", "CNY", "annualRate", "1.00%");
    }

    private static void restore(String name, String value) {
        if (value == null) System.clearProperty(name);
        else System.setProperty(name, value);
    }
}
