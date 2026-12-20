package com.mobileagent.app.rag.adapter;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.mock.AccountTruthProvider;
import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.rag.RagDocument;
import com.mobileagent.app.rag.config.RagRetrievalConfiguration;
import com.mobileagent.app.rag.config.SharedProductCatalogConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SharedProductCatalogReaderTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Seed> SEED_TYPE = new TypeReference<>() { };
    private static final String SEED_RESOURCE = "/db/demo-product-catalog-2026-11-25-v1.json";
    private static final String SCHEMA_RESOURCE = "/db/demo-product-catalog-v1.sql";

    @TempDir
    Path tempDirectory;

    @Test
    @DisplayName("versioned SQLite reader returns the exact 49-item seed to RAG and recommendation callers")
    void readsVersionedSeedFromReadOnlyDatabase() throws Exception {
        Seed seed = readSeed();
        Path database = createDatabase(seed);
        SharedProductCatalogReader reader = new SharedProductCatalogConfiguration()
                .sharedProductCatalogReader(new MockEnvironment()
                        .withProperty(SharedProductCatalogReader.DATABASE_PROPERTY, database.toString()));

        SharedProductCatalogReader.CatalogSnapshot snapshot = reader.snapshot();
        List<ProductCatalog.Product> expected = ProductCatalog.all().stream()
                .sorted(Comparator.comparing(ProductCatalog.Product::code)).toList();

        assertThat(reader.isDatabaseBacked()).isTrue();
        assertThat(snapshot.version()).isEqualTo("demo-catalog-2026-11-25-v1");
        assertThat(snapshot.sourceRevision()).isEqualTo(seed.sourceRevision());
        assertThat(snapshot.sourceCatalogSha256()).isEqualTo(seed.sourceCatalogSha256());
        assertThat(snapshot.seedSha256()).isEqualTo(sha256(resourceBytes(SEED_RESOURCE)));
        assertThat(reader.catalogVersion()).isEqualTo(seed.catalogVersion());
        assertThat(snapshot.products()).hasSize(49).containsExactlyElementsOf(expected);
        assertThat(snapshot.products()).containsExactlyElementsOf(seed.products());
        assertThat(reader.get()).containsExactlyElementsOf(expected);
        assertThat(reader.findByCodeOrName("P00001")).contains(ProductCatalog.find("P00001").orElseThrow());
        assertThat(reader.findByCodeOrName("  稳利宝稳健版 "))
                .contains(ProductCatalog.find("稳利宝稳健版").orElseThrow());

        List<RagDocument> documents = new RagRetrievalConfiguration()
                .productCatalogDocumentSource(reader).loadAll();
        assertThat(documents).hasSize(49);
        assertThat(documents).allSatisfy(document -> assertThat(document.getMetadata()
                .get(ProductCatalogDocumentSource.METADATA_SOURCE_VERSION)).isEqualTo(seed.catalogVersion()));
        assertThat(documents).extracting(RagDocument::getId)
                .containsExactlyElementsOf(expected.stream().map(p -> "product:" + p.code()).toList());

        assertThatThrownBy(() -> {
            try (Connection connection = AccountTruthProvider.openReadOnly(database);
                 Statement statement = connection.createStatement()) {
                statement.executeUpdate("INSERT INTO demo_product_catalog_release"
                        + " (catalog_key, catalog_version, source_revision, source_catalog_sha256,"
                        + " source_database_sha256, seed_sha256, product_count, release_status)"
                        + " VALUES ('DEMO', 'must-not-write', 'test', '" + "0".repeat(64) + "', '"
                        + "0".repeat(64) + "', '" + "0".repeat(64) + "', 1, 'RETIRED')");
            }
        }).isInstanceOfSatisfying(SQLException.class,
                error -> assertThat(error.getMessage()).containsIgnoringCase("readonly"));
    }

    @Test
    @DisplayName("configured missing database fails closed and is not created")
    void missingConfiguredDatabaseDoesNotFallBackOrCreateFile() {
        Path missing = tempDirectory.resolve("does-not-exist.db");

        assertThatThrownBy(() -> new SharedProductCatalogReader(missing).all())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not a file");
        assertThat(missing).doesNotExist();
    }

    @Test
    @DisplayName("database-backed reader rejects a missing active release instead of using the static catalog")
    void missingActiveReleaseFailsClosed() throws Exception {
        Path database = tempDirectory.resolve("empty-catalog.db");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
             Statement statement = connection.createStatement()) {
            executeSchema(statement);
        }

        assertThatThrownBy(() -> new SharedProductCatalogReader(database).all())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no active DEMO product catalog release");
    }

    @Test
    @DisplayName("unconfigured reader keeps the existing static compatibility source")
    void noPathUsesStaticCompatibilitySource() {
        SharedProductCatalogReader reader = new SharedProductCatalogReader();

        assertThat(reader.isDatabaseBacked()).isFalse();
        assertThat(reader.all()).containsExactlyElementsOf(ProductCatalog.all().stream()
                .sorted(Comparator.comparing(ProductCatalog.Product::code)).toList());
    }

    private Path createDatabase(Seed seed) throws Exception {
        Path database = tempDirectory.resolve("catalog.db");
        String seedSha = sha256(resourceBytes(SEED_RESOURCE));
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
             Statement statement = connection.createStatement()) {
            executeSchema(statement);
            try (PreparedStatement release = connection.prepareStatement(
                    "INSERT INTO demo_product_catalog_release"
                            + " (catalog_key, catalog_version, source_revision, source_catalog_sha256,"
                            + " source_database_sha256, seed_sha256, product_count, release_status)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, 'ACTIVE')")) {
                release.setString(1, seed.catalogKey());
                release.setString(2, seed.catalogVersion());
                release.setString(3, seed.sourceRevision());
                release.setString(4, seed.sourceCatalogSha256());
                release.setString(5, "0".repeat(64));
                release.setString(6, seedSha);
                release.setInt(7, seed.products().size());
                release.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO demo_product_catalog"
                            + " (catalog_key, catalog_version, product_code, product_name, family, product_type,"
                            + " focus, risk_level, risk_label, yield_text, term, fee, min_invest, assets,"
                            + " unit_price, aliases_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                for (ProductCatalog.Product product : seed.products()) {
                    insert.setString(1, seed.catalogKey());
                    insert.setString(2, seed.catalogVersion());
                    insert.setString(3, product.code());
                    insert.setString(4, product.name());
                    insert.setString(5, product.family());
                    insert.setString(6, product.type());
                    insert.setString(7, product.focus());
                    insert.setString(8, product.riskLevel());
                    insert.setString(9, product.riskLabel());
                    insert.setString(10, product.yieldText());
                    insert.setString(11, product.term());
                    insert.setString(12, product.fee());
                    insert.setString(13, product.minInvest());
                    insert.setString(14, product.assets());
                    insert.setString(15, product.unitPrice());
                    insert.setString(16, JSON.writeValueAsString(product.aliases()));
                    insert.addBatch();
                }
                insert.executeBatch();
            }
        }
        return database;
    }

    private static void executeSchema(Statement statement) throws Exception {
        String schema;
        try (InputStream input = SharedProductCatalogReaderTest.class.getResourceAsStream(SCHEMA_RESOURCE)) {
            if (input == null) {
                throw new IllegalStateException("missing schema resource " + SCHEMA_RESOURCE);
            }
            schema = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        for (String sql : schema.split(";")) {
            if (!sql.isBlank()) {
                statement.execute(sql);
            }
        }
    }

    private static Seed readSeed() throws Exception {
        try (InputStream input = SharedProductCatalogReaderTest.class.getResourceAsStream(SEED_RESOURCE)) {
            if (input == null) {
                throw new IllegalStateException("missing product seed resource " + SEED_RESOURCE);
            }
            return JSON.readValue(input, SEED_TYPE);
        }
    }

    private static byte[] resourceBytes(String resource) throws Exception {
        try (InputStream input = SharedProductCatalogReaderTest.class.getResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("missing resource " + resource);
            }
            return input.readAllBytes();
        }
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    record Seed(String catalogKey, String catalogVersion, String sourceRevision, String sourceCatalogSha256,
                List<ProductCatalog.Product> products) { }
}
