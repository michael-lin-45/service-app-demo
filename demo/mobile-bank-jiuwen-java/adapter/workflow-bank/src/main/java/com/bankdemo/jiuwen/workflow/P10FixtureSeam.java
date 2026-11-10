package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Pins the private fixture to the actual registered recommendation tool result. */
record P10FixtureSeam(String risk, List<Map<String, Object>> products, AccountExpectation account,
                      CatalogBinding catalog) {
    record AccountExpectation(Path database, BigDecimal total, BigDecimal available, String label, String currency) { }

    record CatalogBinding(Path database, String sha256) {
        void verify() throws IOException {
            requireCatalogCold();
            if (!sha256.equals(sha(Files.readAllBytes(database)))) {
                throw new WorkflowAgentHost.Failure("P10_CATALOG_DB_BINDING_INVALID");
            }
            requireCatalogCold();
        }

        private void requireCatalogCold() {
            if (Files.exists(Path.of(database + "-wal")) || Files.exists(Path.of(database + "-journal"))) {
                throw new WorkflowAgentHost.Failure("P10_CATALOG_DB_BINDING_INVALID");
            }
        }
    }

    P10FixtureSeam(String risk, List<Map<String, Object>> products) {
        this(risk, products, null, null);
    }
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(P10FixtureSeam.class);

    static P10FixtureSeam load(String accountDb) throws IOException {
        if (!"true".equalsIgnoreCase(configured("p10.fixture.enabled"))) {
            return null;
        }
        Path root = Path.of("tmp", "test").toRealPath();
        String datasetSetting = configured("p10.fixture.dataset-path");
        String alias = System.getenv("P10_FIXTURE_DATASET");
        Path dataset = privateFile(datasetSetting == null ? alias : datasetSetting, root);
        require(alias == null || alias.isBlank() || privateFile(alias, root).equals(dataset), "P10_SEAM_DATASET_ALIAS_MISMATCH");
        Path db = privateFile(accountDb, root);
        require(!Files.exists(Path.of(db + "-wal")) && !Files.exists(Path.of(db + "-journal")), "P10_SEAM_DB_NOT_COLD");
        byte[] bytes = Files.readAllBytes(dataset);
        String datasetSha = sha(bytes);
        String dbSha = sha(Files.readAllBytes(db));
        require(datasetSha.equals(configured("p10.fixture.dataset-sha256")), "P10_SEAM_DATASET_SHA_MISMATCH");
        require(dbSha.equals(configured("p10.fixture.account-db-sha256")), "P10_SEAM_DB_SHA_MISMATCH");

        JsonNode document = new ObjectMapper().readTree(bytes);
        require("p10-fixture-dataset-v1".equals(document.path("schema").asText())
                && "jiuwen".equals(document.path("target").asText()), "P10_SEAM_SCHEMA_OR_TARGET_MISMATCH");
        String mode = document.path("expectationSource").asText();
        require("db-truth".equals(mode) || "fixture".equals(mode), "P10_SEAM_EXPECTATION_SOURCE_INVALID");
        JsonNode records = document.path("records");
        String risk = text(records.path("risk"), "level");
        require("R2".equals(risk) || "R3".equals(risk), "P10_SEAM_RISK_INVALID");
        JsonNode rows = records.path("products");
        require(rows.isArray() && !rows.isEmpty(), "P10_SEAM_PRODUCTS_MISSING");
        var ids = new HashSet<String>();
        var expected = new ArrayList<Map<String, Object>>();
        boolean nav = "db-truth".equals(mode);
        for (JsonNode row : rows) {
            String id = text(row, "id");
            require(ids.add(id), "P10_SEAM_DUPLICATE_PRODUCT");
            String productRisk = text(row, "risk");
            require(productRisk.matches("R[1-5]"), "P10_SEAM_PRODUCT_RISK_INVALID");
            expected.add(Map.of("code", id, "product", text(row, "name"), "risk", productRisk,
                    "minAmount", decimal(row, "minAmount"), "currency", text(row, "currency"),
                    nav ? "nav" : "annualRate", decimal(row, nav ? "nav" : "annualRatePct") + (nav ? "" : "%")));
        }
        AccountExpectation account = "fixture".equals(mode) ? accountExpectation(db, records.path("account")) : null;
        LOG.info("[P10Fixture] receipt dataset={} sha256={} fixtureFileSha256={} fixtureBodyDigest={} target=jiuwen mode={}",
                dataset, datasetSha, text(document, "fixtureFileSha256"), text(document, "fixtureBodyDigest"), mode);
        LOG.info("[AccountTruth] receipt db={} sha256={} source=CONFIGURED", db, dbSha);
        CatalogBinding catalog = account == null ? null : new CatalogBinding(db, dbSha);
        return new P10FixtureSeam(risk, List.copyOf(expected), account, catalog);
    }

    private static AccountExpectation accountExpectation(Path db, JsonNode account) throws IOException {
        try (var connection = AccountTruthProvider.openReadOnly(db.toString());
             var query = connection.prepareStatement(
                     "SELECT 1 FROM sqlite_schema WHERE type = 'table' AND name = 'p10_fixture_account_total'");
             var result = query.executeQuery()) {
            if (!result.next()) {
                return null;
            }
        } catch (SQLException failure) {
            throw new IOException("P10_SEAM_ACCOUNT_SCHEMA_UNAVAILABLE", failure);
        }
        return new AccountExpectation(db, new BigDecimal(decimal(account, "balance")),
                new BigDecimal(decimal(account, "availableBalance")), text(account, "accountLabel"), text(account, "currency"));
    }

    private static Path privateFile(String configured, Path root) throws IOException {
        require(configured != null && !configured.isBlank(), "P10_SEAM_BINDING_MISSING");
        Path path = Path.of(configured);
        require(path.isAbsolute(), "P10_SEAM_PATH_NOT_ABSOLUTE");
        Path actual = path.toRealPath();
        require(actual.startsWith(root) && Files.isRegularFile(actual), "P10_SEAM_OUTSIDE_TMP_TEST");
        return actual;
    }

    private static String configured(String key) {
        String value = System.getProperty(key);
        return value == null || value.isBlank() ? System.getenv(key.replace('.', '_').replace('-', '_').toUpperCase(Locale.ROOT)) : value;
    }

    private static String text(JsonNode row, String key) {
        JsonNode node = row.path(key);
        require(node.isTextual() && !node.asText().isBlank(), "P10_SEAM_FIELD_INVALID: " + key);
        return node.asText();
    }

    private static String decimal(JsonNode row, String key) {
        JsonNode node = row.path(key);
        require(node.isTextual() || node.isNumber(), "P10_SEAM_FIELD_INVALID: " + key);
        return new BigDecimal(node.asText()).toPlainString();
    }

    private static String sha(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void require(boolean condition, String code) {
        if (!condition) throw new IllegalStateException(code);
    }
}
