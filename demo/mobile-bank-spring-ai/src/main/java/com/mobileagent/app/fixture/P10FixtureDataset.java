package com.mobileagent.app.fixture;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.sqlite.SQLiteConfig;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

@Component
@ConditionalOnProperty(prefix = "p10.fixture", name = "enabled", havingValue = "true")
@Slf4j
public final class P10FixtureDataset {
    private static final String ACCOUNT_DB = "workflow.bank.account.db";
    private static final String ACCOUNT_ID = "ACC_SHEN_01";
    private final Account account;
    private final Path database;
    private final String databaseSha;
    private final String customerId;
    private final boolean catalogCustomerBound;
    private final String riskLevel;
    private final List<Product> products;

    public P10FixtureDataset(Environment env, ObjectMapper mapper) throws IOException, SQLException {
        Path configuredRoot = Path.of(env.getProperty("p10.fixture.root", "tmp/test")).toAbsolutePath().normalize();
        require(configuredRoot.endsWith(Path.of("tmp", "test")), "P10 fixture root must end in tmp/test");
        Path root = configuredRoot.toRealPath();
        Path dataset = privateFile(env.getRequiredProperty("p10.fixture.dataset-path"), root);
        String alias = env.getProperty("P10_FIXTURE_DATASET");
        if (alias != null && !alias.isBlank()) {
            require(privateFile(alias, root).equals(dataset), "P10 fixture path alias disagrees");
        }
        database = privateFile(env.getRequiredProperty(ACCOUNT_DB), root);
        byte[] datasetBytes = Files.readAllBytes(dataset);
        String datasetSha = sha256(datasetBytes);
        databaseSha = databaseDigest(database);
        require(datasetSha.equals(env.getRequiredProperty("p10.fixture.dataset-sha256")), "P10 fixture SHA-256 mismatch");
        require(databaseSha.equals(env.getRequiredProperty("p10.fixture.account-db-sha256")), "P10 account DB SHA-256 mismatch");

        JsonNode document = mapper.readTree(datasetBytes);
        require("p10-fixture-dataset-v1".equals(text(document, "schema"))
                && "legacy".equals(text(document, "target")), "P10 fixture schema or target mismatch");
        String mode = text(document, "expectationSource");
        boolean fixtureMode = "fixture".equals(mode);
        require(fixtureMode || "db-truth".equals(mode), "P10 fixture expectation source mismatch");
        JsonNode records = document.path("records");
        riskLevel = text(records.path("risk"), "level");
        customerId = env.getRequiredProperty("banking.customer.customer-id");
        catalogCustomerBound = customerId.equals(env.getProperty("BANKING_CUSTOMER_ID"));
        account = loadAccount(database, customerId, fixtureMode);
        require(databaseSha.equals(databaseDigest(database)), "P10 account DB changed during loading");
        if (!fixtureMode || account.totalBalance() != null) {
            JsonNode expected = records.path("account");
            BigDecimal balanceForComparison = fixtureMode ? account.totalBalance() : account.availableBalance();
            require(account.label().equals(text(expected, "accountLabel"))
                    && account.currency().equals(text(expected, "currency"))
                    && account.availableBalance().compareTo(decimal(expected, "availableBalance")) == 0
                    && balanceForComparison.compareTo(decimal(expected, "balance")) == 0,
                    "P10 fixture account disagrees with the read-only DB");
        }

        JsonNode rows = records.path("products");
        require(rows.isArray() && rows.size() == 3, "P10 fixture must have three products");
        List<Product> loaded = new ArrayList<>();
        String valueKey = fixtureMode ? "annualRatePct" : "nav";
        for (JsonNode row : rows) {
            loaded.add(new Product(text(row, "id"), text(row, "name"), text(row, "currency"),
                    decimal(row, "minAmount"), decimal(row, valueKey), text(row, "risk"), fixtureMode));
        }
        products = List.copyOf(loaded);
        log.info("[P10Fixture] receipt dataset={} sha256={} fixtureFileSha256={} fixtureBodyDigest={} target=legacy mode={}",
                dataset, datasetSha, text(document, "fixtureFileSha256"), text(document, "fixtureBodyDigest"), mode);
        log.info("[AccountTruth] receipt db={} sha256={} source=CONFIGURED origin={}",
                database, databaseSha, accountOrigin(env));
    }

    public Account account() {
        return account;
    }

    public boolean supportsRiskPreference(String preference) {
        return "R2".equals(riskLevel) && "稳健".equals(preference);
    }

    public String unsupportedWealthMessage(String locale) {
        return com.mobileagent.app.i18n.AppLocale.isEnglish(locale)
                ? "The verified test dataset does not cover these selections."
                : "已核验的测试数据不覆盖当前选择。";
    }

    public List<Product> products() {
        return products;
    }

    public List<Product> eligibleProducts() {
        return products.stream().filter(product -> "R1".equals(product.risk()) || "R2".equals(product.risk())).toList();
    }

    public boolean supportsReadOnlyCatalog(String message) {
        return account.totalBalance() != null
                && ("查看全部理财产品".equals(message) || "View all wealth products".equals(message));
    }

    public boolean hasCurrentCatalogRisk() throws SQLException, IOException {
        require(catalogCustomerBound, "P10 catalog requires the explicitly configured account customer");
        require(databaseSha.equals(databaseDigest(database)), "P10 account DB changed before risk lookup");
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        boolean valid;
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database, config.toProperties());
             var pragma = connection.createStatement();
             var statement = connection.prepareStatement("""
                     SELECT r.risk_level, r.expires_at
                     FROM customer_account a JOIN customer_risk_assessment r ON r.customer_id = a.customer_id
                     WHERE a.account_id = ? AND a.customer_id = ? AND a.status = 'ACTIVE'
                       AND r.assessment_status = 'valid'
                     """)) {
            pragma.execute("PRAGMA query_only = ON");
            statement.setString(1, ACCOUNT_ID);
            statement.setString(2, customerId);
            try (var rows = statement.executeQuery()) {
                valid = rows.next() && validUntil(rows.getString(2));
                if (valid) {
                    require("R2".equals(riskLevel) && "稳健".equals(rows.getString(1)) && !rows.next(),
                            "P10 catalog risk disagrees with the read-only DB");
                }
            }
        }
        require(databaseSha.equals(databaseDigest(database)), "P10 account DB changed during risk lookup");
        return valid;
    }

    private static boolean validUntil(String expiresAt) {
        if (expiresAt == null) {
            return false;
        }
        try {
            return LocalDateTime.parse(expiresAt).isAfter(LocalDateTime.now());
        } catch (DateTimeParseException invalid) {
            return false;
        }
    }

    public record Account(String label, BigDecimal availableBalance, String currency, BigDecimal totalBalance) { }

    public record Product(String id, String name, String currency, BigDecimal minAmount,
                          BigDecimal value, String risk, boolean annual) {
        public Map<String, Object> readOnlyCard() {
            return Map.of("name", name, "code", id, "riskLevel", risk,
                    "minInvest", minAmount.toPlainString() + " " + currency,
                    annual ? "yieldText" : "nav", value.toPlainString() + (annual ? "%" : ""),
                    "buyEnabled", false);
        }
    }

    private static Account loadAccount(Path database, String customer, boolean fixtureMode) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database, config.toProperties());
             var pragma = connection.createStatement()) {
            pragma.execute("PRAGMA query_only = ON");
            boolean hasTotalTable = false;
            if (fixtureMode) {
                try (var tables = pragma.executeQuery("""
                        SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'p10_fixture_account_total'
                        """)) {
                    hasTotalTable = tables.next();
                }
            }
            String select = hasTotalTable ? """
                    SELECT a.account_label, a.balance, a.currency, t.total_balance FROM customer_account a
                    LEFT JOIN p10_fixture_account_total t ON t.account_id = a.account_id AND t.customer_id = a.customer_id
                    """ : """
                    SELECT a.account_label, a.balance, a.currency, NULL FROM customer_account a
                    """;
            try (var statement = connection.prepareStatement(select + """
                    WHERE a.account_id = ? AND a.customer_id = ? AND a.status = 'ACTIVE'
                    """)) {
                statement.setString(1, ACCOUNT_ID);
                statement.setString(2, customer);
                try (var rows = statement.executeQuery()) {
                    require(rows.next(), "P10 account is unavailable for the configured customer");
                    String total = rows.getString(4);
                    require(!hasTotalTable || total != null, "P10 fixture total is unavailable for the configured account");
                    Account found = new Account(rows.getString(1), rows.getBigDecimal(2), rows.getString(3),
                            total == null ? null : new BigDecimal(total));
                    require(found.label() != null && found.availableBalance() != null && found.currency() != null
                            && !rows.next(), "P10 account row is malformed or duplicated");
                    return found;
                }
            }
        }
    }

    private static String accountOrigin(Environment env) {
        if (env instanceof ConfigurableEnvironment configurable) {
            var sources = configurable.getPropertySources();
            if (sources.contains("commandLineArgs") && sources.get("commandLineArgs").containsProperty(ACCOUNT_DB)) {
                return "COMMAND_LINE";
            }
            if (System.getProperty(ACCOUNT_DB) != null) {
                return "SYSTEM_PROPERTY";
            }
            if (System.getenv("WORKFLOW_BANK_ACCOUNT_DB") != null) {
                return "ENVIRONMENT_VARIABLE";
            }
        }
        return "CONFIGURATION";
    }

    private static Path privateFile(String value, Path root) throws IOException {
        Path given = Path.of(value);
        require(given.isAbsolute(), "P10 fixture and account DB paths must be absolute");
        Path path = given.toRealPath();
        require(path.startsWith(root) && Files.isRegularFile(path), "P10 fixture or DB is outside the private root");
        return path;
    }

    private static String text(JsonNode node, String key) {
        var value = node.path(key);
        require(value.isTextual() && !value.textValue().isBlank(), "P10 fixture missing " + key);
        return value.textValue();
    }

    private static BigDecimal decimal(JsonNode node, String key) {
        var value = node.path(key);
        require(value.isNumber() || value.isTextual(), "P10 fixture missing decimal " + key);
        return new BigDecimal(value.asText());
    }

    private static String databaseDigest(Path database) throws IOException {
        require(!Files.exists(Path.of(database + "-wal")) && !Files.exists(Path.of(database + "-journal")),
                "P10 account DB must be a standalone cold snapshot");
        return sha256(Files.readAllBytes(database));
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void require(boolean value, String message) {
        if (!value) {
            throw new IllegalStateException(message);
        }
    }
}
