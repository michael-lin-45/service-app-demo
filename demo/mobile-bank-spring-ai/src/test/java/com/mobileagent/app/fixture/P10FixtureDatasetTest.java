package com.mobileagent.app.fixture;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.mock.MockBankingService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class P10FixtureDatasetTest {
    @TempDir
    Path temporary;

    @Test
    void disabledFixtureStillRequiresAccountTruthAndKeepsStandardRecommendations() {
        application().withPropertyValues("p10.fixture.dataset-path=invalid",
                        "workflow.bank.account.db=invalid")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(P10FixtureDataset.class);
                    var service = context.getBean(MockBankingService.class);
                    var balance = service.accountBalanceQuery();
                    assertThat(balance.availableBalance()).isNull();
                    assertThat(balance.message()).contains("未接入账户真源");
                    assertThat(balance.cards()).isEmpty();
                    assertThat(service.wealthFilter("稳健", null, null).cards()).singleElement()
                            .satisfies(card -> assertThat(card.get("kind")).isEqualTo("products"));
                    assertThat(service.wealthFilter("稳健", null, null).message()).contains("稳利宝稳健版");
                });
    }

    @Test
    void dbTruthUsesScopedReadOnlyAccountAndExactProductFields() throws Exception {
        var fixture = fixture("legacy", "db-truth", "31.20");
        fixture.run(context -> {
            assertThat(context).hasSingleBean(P10FixtureDataset.class);
            var service = context.getBean(MockBankingService.class);
            var result = service.accountBalanceQuery();
            assertThat(result.availableBalance()).isEqualByComparingTo("31.20");
            assertThat(result.totalBalance()).isNull();
            assertThat(result.cards()).containsExactly(Map.of("kind", "account", "account",
                    Map.of("accountLabel", "private label", "currency", "CNY", "available", "31.20")));
            assertThat(result.message()).contains("private label", "31.20", "CNY").doesNotContain("总资产");
            assertThat(service.accountBalanceQuery("en").message()).contains("Available balance: CNY 31.20");
            var wealth = service.wealthFilter("稳健", null, null);
            assertThat(wealth.message()).contains("Fund One（001051）: 净值1.0234, 风险R1, 起购100.00元 CNY",
                    "Fund Two（003171）", "Fund Three（519066）");
            assertThat(wealth.cards()).singleElement().satisfies(card -> {
                assertThat(card.get("kind")).isEqualTo("products");
                assertThat((List<?>) card.get("products")).hasSize(3);
                assertThat(((List<?>) card.get("products")).get(0)).isEqualTo(Map.of("name", "Fund One",
                        "code", "001051", "riskLevel", "R1", "nav", "1.0234", "minInvest", "100.00 CNY",
                        "buyEnabled", false));
            });
        });
        assertThat(sha(fixture.db())).isEqualTo(fixture.dbSha());
    }

    @Test
    void fixtureFiltersRequireSupportedRiskTypeAndFocus() throws Exception {
        fixture("legacy", "db-truth", "31.20").run(context -> {
            var service = context.getBean(MockBankingService.class);
            assertThat(service.wealthFilter("稳健", "基金", "全部").message()).contains("001051", "003171", "519066");
            for (var rejected : java.util.List.of(service.wealthFilter("激进", "基金", "全部"),
                    service.wealthFilter("保守", "基金", "全部"),
                    service.wealthFilter("R5", "基金", "全部"),
                    service.wealthFilter("稳健", "保险", "全部"),
                    service.wealthFilter("稳健", "基金", "科技"))) {
                assertThat(rejected.success()).isFalse();
                assertThat(rejected.cards()).isEmpty();
                assertThat(rejected.message()).contains("不覆盖").doesNotContain("001051", "003171", "519066", "稳利宝");
            }
        });
    }

    @Test
    void canonicalFixtureUsesItsAnnualRatesAndTheSameAccountDatabase() throws Exception {
        fixture("legacy", "fixture", "999.00").run(context -> {
            assertThat(context).hasSingleBean(P10FixtureDataset.class);
            var service = context.getBean(MockBankingService.class);
            assertThat(service.accountBalanceQuery().availableBalance()).isEqualByComparingTo("31.20");
            assertThat(service.accountBalanceQuery().totalBalance()).isNull();
            assertThat(service.wealthFilter("稳健", null, null).message()).contains("年化收益1.0234%");
        });
    }

    @Test
    void fixtureProjectsAnIndependentTotalFromTheScopedAccount() throws Exception {
        var f = withFixtureTotal("fixture", "customer", "ACC_SHEN_01", "42.50", "31.20");
        f.run(context -> {
            var service = context.getBean(MockBankingService.class);
            var result = service.accountBalanceQuery();
            assertThat(result.totalBalance()).isEqualByComparingTo("42.50");
            assertThat(result.availableBalance()).isEqualByComparingTo("31.20");
            assertThat(result.cards()).containsExactly(Map.of("kind", "account", "account",
                    Map.of("accountLabel", "private label", "currency", "CNY", "available", "31.20", "total", "42.50")));
            assertThat(service.accountBalanceQuery("en").message()).contains("Account balance: CNY 42.50");
        });
        assertThat(sha(f.db())).isEqualTo(f.dbSha());
    }

    @ParameterizedTest
    @CsvSource({"customer, 稳健, 1, true", "other, 稳健, 1, false", "customer, 稳健, -1, false",
            "customer, 激进, 1, mismatch"})
    void catalogRiskComesFromTheCurrentAccountCustomer(String assessedCustomer, String level, int expiryDays,
                                                       String expected)
            throws Exception {
        var f = withFixtureTotal("fixture", "customer", "ACC_SHEN_01", "42.50", "31.20");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + f.db());
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE customer_risk_assessment (customer_id, risk_level, assessment_status, expires_at)");
            try (var insert = connection.prepareStatement("INSERT INTO customer_risk_assessment VALUES (?, ?, 'valid', ?)")) {
                insert.setString(1, assessedCustomer);
                insert.setString(2, level);
                insert.setString(3, LocalDateTime.now().plusDays(expiryDays).toString());
                insert.executeUpdate();
            }
        }
        var pinned = new Fixture(f.root(), f.dataset(), f.db(), f.datasetSha(), sha(f.db()));
        pinned.run(context -> assertThatThrownBy(context.getBean(P10FixtureDataset.class)::hasCurrentCatalogRisk)
                .hasMessage("P10 catalog requires the explicitly configured account customer"));
        pinned.runner().withPropertyValues("BANKING_CUSTOMER_ID=customer").run(context -> {
            var data = context.getBean(P10FixtureDataset.class);
            assertThat(data.supportsReadOnlyCatalog("查看全部理财产品")).isTrue();
            assertThat(data.supportsReadOnlyCatalog("View all wealth products")).isTrue();
            assertThat(data.supportsReadOnlyCatalog("看看有什么理财产品")).isFalse();
            if ("mismatch".equals(expected)) {
                assertThatThrownBy(data::hasCurrentCatalogRisk).hasMessage("P10 catalog risk disagrees with the read-only DB");
            } else {
                assertThat(data.hasCurrentCatalogRisk()).isEqualTo(Boolean.parseBoolean(expected));
            }
        });
    }

    @Test
    void dbTruthIgnoresTheFixtureTotalTable() throws Exception {
        withFixtureTotal("db-truth", "customer", "ACC_SHEN_01", "42.50", "31.20").run(context -> {
            var result = context.getBean(MockBankingService.class).accountBalanceQuery();
            assertThat(result.totalBalance()).isNull();
            assertThat(result.availableBalance()).isEqualByComparingTo("31.20");
            assertThat(context.getBean(P10FixtureDataset.class).supportsReadOnlyCatalog("查看全部理财产品")).isFalse();
        });
    }

    @ParameterizedTest
    @CsvSource({
            "other, ACC_SHEN_01, 42.50, 31.20, P10 fixture total is unavailable for the configured account",
            "customer, other-account, 42.50, 31.20, P10 fixture total is unavailable for the configured account",
            "customer, ACC_SHEN_01, 999.00, 31.20, P10 fixture account disagrees with the read-only DB",
            "customer, ACC_SHEN_01, 42.50, 99.00, P10 fixture account disagrees with the read-only DB"
    })
    void rejectsMissingOrMismatchedFixtureAccount(String customer, String account, String total, String available,
                                                  String failure) throws Exception {
        withFixtureTotal("fixture", customer, account, total, available).run(context ->
                assertThat(context.getStartupFailure()).hasRootCauseMessage(failure));
    }

    @Test
    void rejectsWrongTargetWithAnOtherwiseMatchingFileHash() throws Exception {
        fixture("jiuwen", "db-truth", "31.20").run(context ->
                assertThat(context.getStartupFailure()).hasRootCauseMessage("P10 fixture schema or target mismatch"));
    }

    @Test
    void rejectsADeclaredFixtureOrDatabaseHashThatDisagrees() throws Exception {
        var f = fixture("legacy", "db-truth", "31.20");
        f.runner().withPropertyValues("p10.fixture.dataset-sha256=" + "0".repeat(64)).run(context ->
                assertThat(context.getStartupFailure()).hasRootCauseMessage("P10 fixture SHA-256 mismatch"));
        f.runner().withPropertyValues("p10.fixture.account-db-sha256=" + "0".repeat(64)).run(context ->
                assertThat(context.getStartupFailure()).hasRootCauseMessage("P10 account DB SHA-256 mismatch"));
    }

    @Test
    void rejectsCustomerOrFixtureAccountDisagreement() throws Exception {
        var f = fixture("legacy", "db-truth", "900.00");
        f.run(context -> assertThat(context.getStartupFailure())
                .hasRootCauseMessage("P10 fixture account disagrees with the read-only DB"));
        f.runner().withPropertyValues("banking.customer.customer-id=another-customer").run(context ->
                assertThat(context.getStartupFailure()).hasRootCauseMessage("P10 account is unavailable for the configured customer"));
    }

    @Test
    void rejectsSameBytesOutsideThePrivateFixtureRoot() throws Exception {
        var f = fixture("legacy", "db-truth", "31.20");
        var outside = Files.copy(f.dataset(), temporary.resolve("outside.json"));
        f.runner().withPropertyValues("p10.fixture.dataset-path=" + outside).run(context ->
                assertThat(context.getStartupFailure()).hasRootCauseMessage("P10 fixture or DB is outside the private root"));
    }

    private static ApplicationContextRunner application() {
        return new ApplicationContextRunner().withBean(ObjectMapper.class, ObjectMapper::new)
                .withUserConfiguration(P10FixtureDataset.class, MockBankingService.class);
    }

    private Fixture withFixtureTotal(String mode, String customer, String account, String total, String available)
            throws Exception {
        var f = fixture("legacy", mode, available);
        if ("fixture".equals(mode)) {
            var mapper = new ObjectMapper();
            var document = mapper.readTree(f.dataset().toFile());
            ((com.fasterxml.jackson.databind.node.ObjectNode) document.path("records").path("account"))
                    .put("balance", "42.50");
            mapper.writeValue(f.dataset().toFile(), document);
        }
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + f.db());
             var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE p10_fixture_account_total (
                        customer_id TEXT NOT NULL, account_id TEXT NOT NULL, total_balance TEXT NOT NULL,
                        PRIMARY KEY(customer_id, account_id)
                    )
                    """);
            try (var insert = connection.prepareStatement("INSERT INTO p10_fixture_account_total VALUES (?, ?, ?)")) {
                insert.setString(1, customer);
                insert.setString(2, account);
                insert.setString(3, total);
                insert.executeUpdate();
            }
        }
        return new Fixture(f.root(), f.dataset(), f.db(), sha(f.dataset()), sha(f.db()));
    }

    private Fixture fixture(String target, String mode, String balance) throws Exception {
        Path root = Files.createDirectories(temporary.resolve("tmp").resolve("test"));
        Path db = root.resolve("account.db");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE customer_account (account_id, customer_id, status, account_label, balance, currency)");
            statement.execute("INSERT INTO customer_account VALUES ('ACC_SHEN_01','customer','ACTIVE','private label',31.20,'CNY')");
        }
        Path dataset = root.resolve("dataset.json");
        String key = "fixture".equals(mode) ? "annualRatePct" : "nav";
        Files.writeString(dataset, """
                {"schema":"p10-fixture-dataset-v1","target":"%s","expectationSource":"%s",
                 "fixtureFileSha256":"fixture-file","fixtureBodyDigest":"fixture-body",
                 "records":{"account":{"accountLabel":"private label","currency":"CNY","balance":"%s","availableBalance":"%s"},
                    "risk":{"level":"R2"},"products":[
                      {"id":"001051","name":"Fund One","currency":"CNY","minAmount":"100.00","%s":"1.0234","risk":"R1"},
                      {"id":"003171","name":"Fund Two","currency":"CNY","minAmount":"10.00","%s":"1.0000","risk":"R2"},
                      {"id":"519066","name":"Fund Three","currency":"CNY","minAmount":"50.00","%s":"1.0500","risk":"R2"}]}}
                """.formatted(target, mode, balance, balance, key, key, key));
        return new Fixture(root, dataset, db, sha(dataset), sha(db));
    }

    private static String sha(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    private record Fixture(Path root, Path dataset, Path db, String datasetSha, String dbSha) {
        ApplicationContextRunner runner() {
            return application().withPropertyValues("p10.fixture.enabled=true",
                    "p10.fixture.root=" + root, "p10.fixture.dataset-path=" + dataset,
                    "p10.fixture.dataset-sha256=" + datasetSha, "workflow.bank.account.db=" + db,
                    "p10.fixture.account-db-sha256=" + dbSha, "banking.customer.customer-id=customer");
        }

        void run(org.springframework.boot.test.context.runner.ContextConsumer<
                org.springframework.boot.test.context.assertj.AssertableApplicationContext> consumer) {
            runner().run(consumer);
        }
    }
}
