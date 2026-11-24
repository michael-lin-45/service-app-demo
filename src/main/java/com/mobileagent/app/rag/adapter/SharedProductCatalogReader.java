package com.mobileagent.app.rag.adapter;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.mock.AccountTruthProvider;
import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.rag.RagEvidenceFormat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Read-only access to the versioned demo product catalog shared by recommendation and RAG.
 *
 * <p>When {@code workflow.bank.product-catalog.db} is configured this reader requires one active
 * {@code DEMO} release in {@code demo_product_catalog_release}; it never creates a database and
 * never falls back when the configured file or release is missing. With no configured path, it
 * retains the existing in-memory {@link ProductCatalog} as a compatibility source while callers
 * migrate to the shared release.</p>
 */
public final class SharedProductCatalogReader implements Supplier<Collection<ProductCatalog.Product>> {

    public static final String DATABASE_PROPERTY = "workflow.bank.product-catalog.db";
    public static final String DATABASE_ENV = "WORKFLOW_BANK_PRODUCT_CATALOG_DB";
    public static final String CATALOG_KEY = "DEMO";

    private static final String STATIC_VERSION = RagEvidenceFormat.KNOWLEDGE_VERSION;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() { };

    private final Path databasePath;

    /** Uses the legacy in-memory catalog when no DB path has been configured. */
    public SharedProductCatalogReader() {
        this.databasePath = null;
    }

    /** Creates a strict DB-backed reader. The path must be absolute. */
    public SharedProductCatalogReader(Path databasePath) {
        if (databasePath == null || !databasePath.isAbsolute()) {
            throw new IllegalArgumentException("product catalog database path must be absolute");
        }
        this.databasePath = databasePath.normalize();
    }

    @Override
    public Collection<ProductCatalog.Product> get() {
        return all();
    }

    /** Loads one immutable, code-sorted catalog snapshot. */
    public List<ProductCatalog.Product> all() {
        return snapshot().products();
    }

    /** Returns the current release metadata together with its products. */
    public CatalogSnapshot snapshot() {
        if (databasePath == null) {
            List<ProductCatalog.Product> products = ProductCatalog.all().stream()
                    .sorted(java.util.Comparator.comparing(ProductCatalog.Product::code))
                    .toList();
            return new CatalogSnapshot(STATIC_VERSION, "", "", "", products, false);
        }
        if (!Files.isRegularFile(databasePath)) {
            throw new IllegalStateException("configured product catalog database is not a file: " + databasePath);
        }

        try (Connection connection = AccountTruthProvider.openReadOnly(databasePath)) {
            Release release = readActiveRelease(connection);
            List<ProductCatalog.Product> products = readProducts(connection, release);
            if (products.size() != release.productCount()) {
                throw new IllegalStateException("product catalog release " + release.version()
                        + " declares " + release.productCount() + " rows but contains " + products.size());
            }
            return new CatalogSnapshot(release.version(), release.sourceRevision(),
                    release.sourceCatalogSha256(), release.seedSha256(), products, true);
        } catch (SQLException failed) {
            throw new IllegalStateException("unable to read configured product catalog database: " + databasePath,
                    failed);
        }
    }

    /** Returns the active release version without loading its product rows. */
    public String catalogVersion() {
        if (databasePath == null) {
            return STATIC_VERSION;
        }
        if (!Files.isRegularFile(databasePath)) {
            throw new IllegalStateException("configured product catalog database is not a file: " + databasePath);
        }
        try (Connection connection = AccountTruthProvider.openReadOnly(databasePath)) {
            return readActiveRelease(connection).version();
        } catch (SQLException failed) {
            throw new IllegalStateException("unable to read configured product catalog release: " + databasePath,
                    failed);
        }
    }

    /** Exact lookup by code, canonical name, or one of the catalog aliases. */
    public Optional<ProductCatalog.Product> findByCodeOrName(String raw) {
        String key = normalize(raw);
        if (key.isEmpty()) {
            return Optional.empty();
        }
        return all().stream().filter(product -> normalize(product.code()).equals(key)
                        || normalize(product.name()).equals(key)
                        || product.aliases().stream().anyMatch(alias -> normalize(alias).equals(key)))
                .findFirst();
    }

    public boolean isDatabaseBacked() {
        return databasePath != null;
    }

    public Path databasePath() {
        return databasePath;
    }

    private static Release readActiveRelease(Connection connection) throws SQLException {
        String sql = "SELECT catalog_version, source_revision, source_catalog_sha256, seed_sha256, product_count"
                + " FROM demo_product_catalog_release"
                + " WHERE catalog_key = ? AND release_status = 'ACTIVE'";
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setString(1, CATALOG_KEY);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalStateException("no active DEMO product catalog release in configured database");
                }
                Release release = new Release(required(rows, "catalog_version"),
                        required(rows, "source_revision"), required(rows, "source_catalog_sha256"),
                        required(rows, "seed_sha256"), rows.getInt("product_count"));
                if (rows.next()) {
                    throw new IllegalStateException("multiple active DEMO product catalog releases in configured database");
                }
                if (release.productCount() < 1 || !isSha256(release.sourceCatalogSha256())
                        || !isSha256(release.seedSha256())) {
                    throw new IllegalStateException("invalid metadata for active DEMO product catalog release "
                            + release.version());
                }
                return release;
            }
        }
    }

    private static List<ProductCatalog.Product> readProducts(Connection connection, Release release) throws SQLException {
        String sql = "SELECT product_code, product_name, family, product_type, focus, risk_level, risk_label,"
                + " yield_text, term, fee, min_invest, assets, unit_price, aliases_json"
                + " FROM demo_product_catalog WHERE catalog_key = ? AND catalog_version = ? ORDER BY product_code";
        List<ProductCatalog.Product> products = new ArrayList<>();
        Set<String> codes = new HashSet<>();
        Set<String> names = new HashSet<>();
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setString(1, CATALOG_KEY);
            query.setString(2, release.version());
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String code = required(rows, "product_code");
                    String name = required(rows, "product_name");
                    if (!codes.add(code) || !names.add(normalize(name))) {
                        throw new IllegalStateException("duplicate product code or name in DEMO catalog release "
                                + release.version());
                    }
                    List<String> aliases;
                    try {
                        aliases = JSON.readValue(required(rows, "aliases_json"), STRING_LIST);
                    } catch (IOException malformed) {
                        throw new IllegalStateException("invalid aliases_json for product " + code, malformed);
                    }
                    products.add(new ProductCatalog.Product(code, name,
                            required(rows, "family"), required(rows, "product_type"),
                            required(rows, "focus"), required(rows, "risk_level"), required(rows, "risk_label"),
                            required(rows, "yield_text"), required(rows, "term"), required(rows, "fee"),
                            required(rows, "min_invest"), required(rows, "assets"),
                            required(rows, "unit_price"), List.copyOf(aliases)));
                }
            }
        }
        return List.copyOf(products);
    }

    private static String required(ResultSet rows, String column) throws SQLException {
        String value = rows.getString(column);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("product catalog column is missing or blank: " + column);
        }
        return value;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }

    private static boolean isSha256(String value) {
        return value != null && value.matches("(?i)[0-9a-f]{64}");
    }

    private record Release(String version, String sourceRevision, String sourceCatalogSha256,
                           String seedSha256, int productCount) { }

    public record CatalogSnapshot(String version, String sourceRevision, String sourceCatalogSha256,
                                  String seedSha256, List<ProductCatalog.Product> products,
                                  boolean databaseBacked) {
        public CatalogSnapshot {
            products = List.copyOf(products);
        }
    }
}
