package com.mobileagent.app.mock;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.tools.ScriptProcessSupport;
import com.mobileagent.app.workflow.AccountBalanceGraphConfig;
import com.mobileagent.app.workflow.ScriptExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SpringWealthAccountSourceBindingTest {

    private static final String PURCHASE_SCRIPT = "scripts/wealth/FUND_PURCHASE/fund_purchase.py";
    private static final String OWNER = "DEMO-FIXTURE-OWNER";

    @TempDir
    Path sandbox;

    @AfterEach
    void resetAccountSelection() {
        AccountTruthProvider.configure(null, AccountTruthProvider.ORIGIN_NONE);
    }

    @Test
    void balanceAndRealWealthPythonReadTheSamePhysicallySelectedDatabase() throws Exception {
        Path adjacent = prepareScriptsAndAdjacentDatabase();
        Path selected = sandbox.resolve("selected source").resolve("accounts.db");
        createDatabase(selected, "9021.75");
        bind(selected.toString(), adjacent.toString(), adjacent.toString());

        var resolved = AccountTruthProvider.resolveLocation();
        assertThat(resolved.source()).isEqualTo(AccountTruthProvider.PathSource.CONFIGURED);
        assertThat(resolved.origin()).isEqualTo(AccountTruthProvider.ORIGIN_COMMAND_LINE);
        assertThat(Files.isSameFile(resolved.path(), selected)).isTrue();
        assertThat(Files.isSameFile(resolved.path(), adjacent)).isFalse();

        var actualBank = bank();
        var balance = actualBank.accountBalanceQuery();
        assertThat(balance.success()).isTrue();
        assertThat(balance.availableBalance()).isEqualByComparingTo("9021.75");
        assertThat(balance.totalBalance()).isNull();
        assertThat(balance.frozenAmount()).isNull();
        assertThat(balance.fundValue()).isNull();
        assertThat(balance.threeMonthIncome()).isNull();
        assertThat(balance.message()).contains("9021.75", "资产合计与持仓数据尚未接入")
                .doesNotContain("328650.00", "120000.00");
        assertThat(balance.accountId()).isEqualTo("ACC-SHARED");
        assertThat(balance.cards()).containsExactly(Map.of("kind", "account", "account",
                Map.of("accountLabel", "Fixture account", "currency", "CNY", "available", "9021.75")));
        var graph = new AccountBalanceGraphConfig(null, null, actualBank, new ObjectMapper(), null, null);
        Map<String, Object> graphOutput =
                ReflectionTestUtils.invokeMethod(graph, "executeBalanceQueryNode", new OverAllState());
        assertThat(graphOutput).containsEntry("__readonlyCards", balance.cards());

        var python = listOwnerAccounts();
        assertThat(python.isSuccess()).isTrue();
        var output = new ObjectMapper().valueToTree(python.getData());
        var accounts = output.path("accounts");
        assertThat(accounts.size()).isEqualTo(1);
        assertThat(accounts.get(0).path("accountId").asText()).isEqualTo("ACC-SHARED");
        assertThat(accounts.get(0).path("balance").decimalValue()).isEqualByComparingTo(balance.availableBalance());
        assertThat(accounts.get(0).path("balance").decimalValue()).isNotEqualByComparingTo("100.01");

        // Verify the selected file in the ProcessBuilder used by the real, allowlisted wealth script.
        var command = ScriptProcessSupport.pythonArgv(PURCHASE_SCRIPT,
                new String[]{"--action", "list_accounts", "--customer-id", OWNER}, sandbox);
        var child = new ProcessBuilder(command).directory(sandbox.toFile());
        var execution = ScriptProcessSupport.execute(child, 10);
        var response = new ObjectMapper().readTree(execution.output().trim());
        assertThat(execution.exitCode()).isZero();
        assertThat(response.path("success").asBoolean()).isTrue();
        Path childDatabase = Path.of(child.environment().get(AccountTruthProvider.DB_ENV));
        assertThat(Files.isSameFile(resolved.path(), childDatabase)).isTrue();
        assertThat(Files.isSameFile(adjacent, childDatabase)).isFalse();
    }

    @Test
    void invalidExplicitSelectionNeverFallsBackOrCreatesAnEmptyDatabase() throws Exception {
        Path adjacent = prepareScriptsAndAdjacentDatabase();

        bind("relative.db", adjacent.toString(), adjacent.toString());
        assertThat(AccountTruthProvider.resolveLocation().source()).isEqualTo(AccountTruthProvider.PathSource.NONE);
        assertThat(bank().accountBalanceQuery().success()).isFalse();
        assertThat(bank().accountBalanceQuery().availableBalance()).isNull();
        assertThat(bank().accountBalanceQuery().cards()).isEmpty();
        assertThat(listOwnerAccounts().isSuccess()).isFalse();

        Path missing = sandbox.resolve("missing-selected.db");
        bind(missing.toString(), adjacent.toString(), adjacent.toString());
        assertThat(AccountTruthProvider.resolveLocation().source()).isEqualTo(AccountTruthProvider.PathSource.NONE);
        assertThat(bank().accountBalanceQuery().success()).isFalse();
        assertThat(listOwnerAccounts().isSuccess()).isFalse();
        assertThat(missing).doesNotExist();

        // A direct CLI (outside Java dispatch) must also fail if its explicit file is absent.
        var command = ScriptProcessSupport.pythonArgv(PURCHASE_SCRIPT,
                new String[]{"--action", "list_accounts", "--customer-id", OWNER}, sandbox);
        var direct = new ProcessBuilder(command).directory(sandbox.toFile());
        direct.environment().put(AccountTruthProvider.DB_ENV, missing.toString());
        var process = direct.start();
        try {
            assertThat(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var response = new ObjectMapper().readTree(process.getInputStream().readAllBytes());
            assertThat(response.path("success").asBoolean()).isFalse();
            assertThat(missing).doesNotExist();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    @Test
    void accountCardPreservesBilingualFallbackAndActualCurrency() throws Exception {
        Path selected = sandbox.resolve("selected.db");
        createDatabase(selected, "9021.75");
        bind(selected.toString(), null, null);
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + selected);
             var statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE customer_account SET account_label = ' ', currency = 'USD' WHERE account_id = 'ACC-SHARED'");
            var service = bank();
            var zh = service.accountBalanceQuery("zh-CN");
            var en = service.accountBalanceQuery("en-US");
            assertThat(zh.success()).isTrue();
            assertThat(zh.message()).contains("当前账户", "9021.75 USD").doesNotContain("9021.75元");
            assertThat(zh.cards()).containsExactly(Map.of("kind", "account", "account",
                    Map.of("accountLabel", "当前账户", "currency", "USD", "available", "9021.75")));
            assertThat(en.success()).isTrue();
            assertThat(en.message()).contains("Current account", "USD", "9021.75");
            assertThat(en.cards()).containsExactly(Map.of("kind", "account", "account",
                    Map.of("accountLabel", "Current account", "currency", "USD", "available", "9021.75")));

            statement.executeUpdate("UPDATE customer_account SET currency = ' ' WHERE account_id = 'ACC-SHARED'");
            var unavailable = service.accountBalanceQuery("en-US");
            assertThat(unavailable.success()).isFalse();
            assertThat(unavailable.availableBalance()).isNull();
            assertThat(unavailable.cards()).isEmpty();
            assertThat(unavailable.message()).contains("unavailable");
        }
    }

    @Test
    void precedenceAfterAnAbsentCommandLineIsEnvironmentThenSystemProperty() throws Exception {
        Path envDb = sandbox.resolve("environment.db");
        Path propertyDb = sandbox.resolve("property.db");
        createDatabase(envDb, "20");
        createDatabase(propertyDb, "30");

        bind(null, envDb.toString(), propertyDb.toString());
        assertThat(AccountTruthProvider.resolveLocation().origin())
                .isEqualTo(AccountTruthProvider.ORIGIN_ENVIRONMENT_VARIABLE);
        assertThat(bank().accountBalanceQuery().availableBalance()).isEqualByComparingTo("20");

        bind(null, null, propertyDb.toString());
        assertThat(AccountTruthProvider.resolveLocation().origin())
                .isEqualTo(AccountTruthProvider.ORIGIN_SYSTEM_PROPERTY);
        assertThat(bank().accountBalanceQuery().availableBalance()).isEqualByComparingTo("30");
    }

    private Path prepareScriptsAndAdjacentDatabase() throws Exception {
        Path destination = sandbox.resolve(PURCHASE_SCRIPT);
        Files.createDirectories(destination.getParent());
        Files.copy(Path.of("../../", PURCHASE_SCRIPT), destination);
        Files.copy(Path.of("../../scripts/wealth/db_helper.py"), sandbox.resolve("scripts/wealth/db_helper.py"));
        Path adjacent = sandbox.resolve("scripts/wealth/db/customer_risk.db");
        createDatabase(adjacent, "100.01");
        return adjacent;
    }

    private static void createDatabase(Path db, String balance) throws Exception {
        Files.createDirectories(db.getParent());
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
             var stmt = connection.createStatement()) {
            stmt.execute("""
                    CREATE TABLE customer_account(
                        account_id TEXT, customer_id TEXT, account_type TEXT, account_label TEXT,
                        account_last4 TEXT, balance NUMERIC, currency TEXT, is_default INT, status TEXT)
                    """);
            try (var insert = connection.prepareStatement(
                    "INSERT INTO customer_account VALUES (?, ?, 'SAVINGS', 'Fixture account', '1234', ?, 'CNY', 1, ?)")) {
                for (var row : List.of(
                        List.of("ACC-SHARED", OWNER, balance, "ACTIVE"),
                        List.of("ACC-FOREIGN", "OTHER-FIXTURE-OWNER", "99999", "ACTIVE"),
                        List.of("ACC-INACTIVE", OWNER, "99999", "INACTIVE"))) {
                    for (int i = 0; i < row.size(); i++) {
                        insert.setString(i + 1, row.get(i));
                    }
                    insert.executeUpdate();
                }
            }
        }
    }

    private static MockBankingService bank() {
        var service = new MockBankingService();
        ReflectionTestUtils.setField(service, "demoCustomerId", OWNER);
        return service;
    }

    private ScriptExecutor.ScriptResult listOwnerAccounts() {
        return new ScriptExecutor(sandbox.toString()).execute(
                PURCHASE_SCRIPT, "--action", "list_accounts", "--customer-id", OWNER);
    }

    private static void bind(String command, String env, String property) {
        var environment = new StandardEnvironment();
        var sources = environment.getPropertySources();
        sources.replace("systemEnvironment", new MapPropertySource("systemEnvironment",
                env == null ? Map.of() : Map.of(AccountTruthProvider.DB_ENV, env)));
        sources.replace("systemProperties", new MapPropertySource("systemProperties",
                property == null ? Map.of() : Map.of(AccountTruthProvider.DB_PROPERTY, property)));
        if (command != null) {
            sources.addFirst(new MapPropertySource("commandLineArgs", Map.of(AccountTruthProvider.DB_PROPERTY, command)));
        }
        new AccountTruthEnvironmentBinder(environment);
    }
}
