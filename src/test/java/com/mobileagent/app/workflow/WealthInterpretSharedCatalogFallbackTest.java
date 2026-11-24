package com.mobileagent.app.workflow;

import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.rag.ProductKnowledgeEvidence;
import com.mobileagent.app.rag.RagKnowledgeResult;
import com.mobileagent.app.rag.RagKnowledgeService;
import com.mobileagent.app.rag.RagOutcome;
import com.mobileagent.app.rag.adapter.SharedProductCatalogReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

class WealthInterpretSharedCatalogFallbackTest {

    private static final String PRODUCT_CODE = "DBONLY-99999";
    private static final String PRODUCT_NAME = "数据库专属理财";
    private static final String CATALOG_VERSION = "db-only-catalog-test-v1";
    private static final String YIELD_MARKER = "DB_ONLY_YIELD_97.31%";

    @TempDir
    Path tempDirectory;

    @Test
    void disabledRagResolvesDbOnlyCodeAndUsesReaderFactsAndVersion() throws Exception {
        Path database = createDbOnlyCatalog();
        WealthInterpretGraphConfig graph = graph(database, provider(null), false);

        assertThat(ProductCatalog.find(PRODUCT_CODE)).isEmpty();
        assertThat(graph.productCodedIn("请解释 " + PRODUCT_CODE))
                .extracting(ProductCatalog.Product::code)
                .isEqualTo(PRODUCT_CODE);

        RagKnowledgeResult result = graph.resolveKnowledge(PRODUCT_NAME, "请介绍这款产品");
        assertThat(result.retrievalOutcome()).isNull();
        assertThat(result.businessOutcome()).isEqualTo(RagOutcome.FALLBACK_HIT);
        assertThat(result.evidenceText()).contains(YIELD_MARKER);
        assertThat(result.knowledgeVersion()).isEqualTo(CATALOG_VERSION);
        assertThat(result.diagnostics())
                .containsEntry("target_product_code", PRODUCT_CODE)
                .containsEntry("fallback_source_version", CATALOG_VERSION);

        ProductKnowledgeEvidence evidence = ProductKnowledgeEvidence.from(PRODUCT_NAME, result);
        assertThat(evidence.productName()).isEqualTo(PRODUCT_NAME);
        assertThat(evidence.references()).containsExactly(new ProductKnowledgeEvidence.Reference(
                "product:" + PRODUCT_CODE, PRODUCT_CODE, CATALOG_VERSION));
    }

    @Test
    void ragServiceExceptionFallsBackToTheSameReaderSnapshot() throws Exception {
        Path database = createDbOnlyCatalog();
        RagKnowledgeService failingService = (productName, userQuestion) -> {
            throw new IllegalStateException("test-only RAG failure");
        };
        WealthInterpretGraphConfig graph = graph(database, provider(failingService), true);

        RagKnowledgeResult result = graph.resolveKnowledge(PRODUCT_NAME, "请介绍这款产品");

        assertThat(result.retrievalOutcome()).isNull();
        assertThat(result.businessOutcome()).isEqualTo(RagOutcome.FALLBACK_HIT);
        assertThat(result.evidenceText()).contains(YIELD_MARKER);
        assertThat(result.knowledgeVersion()).isEqualTo(CATALOG_VERSION);
        assertThat(ProductKnowledgeEvidence.from(PRODUCT_NAME, result).references())
                .containsExactly(new ProductKnowledgeEvidence.Reference(
                        "product:" + PRODUCT_CODE, PRODUCT_CODE, CATALOG_VERSION));
    }

    private WealthInterpretGraphConfig graph(Path database, ObjectProvider<RagKnowledgeService> provider,
                                             boolean ragEnabled) {
        return new WealthInterpretGraphConfig(null, null, null, null, null, null, null,
                provider, ragEnabled, new SharedProductCatalogReader(database));
    }

    private static ObjectProvider<RagKnowledgeService> provider(RagKnowledgeService service) {
        DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        if (service != null) {
            beanFactory.registerSingleton("ragKnowledgeService", service);
        }
        return beanFactory.getBeanProvider(RagKnowledgeService.class);
    }

    private Path createDbOnlyCatalog() throws Exception {
        Path database = tempDirectory.resolve("db-only-catalog.sqlite").toAbsolutePath();
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
             Statement statement = connection.createStatement()) {
            String schema;
            try (InputStream input = getClass().getResourceAsStream("/db/demo-product-catalog-v1.sql")) {
                if (input == null) throw new IllegalStateException("missing product catalog schema");
                schema = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            }
            for (String sql : schema.split(";")) {
                if (!sql.isBlank()) statement.execute(sql);
            }
            try (PreparedStatement release = connection.prepareStatement(
                    "INSERT INTO demo_product_catalog_release"
                            + " (catalog_key, catalog_version, source_revision, source_catalog_sha256,"
                            + " source_database_sha256, seed_sha256, product_count, release_status)"
                            + " VALUES ('DEMO', ?, 'test-only', ?, ?, ?, 1, 'ACTIVE')")) {
                release.setString(1, CATALOG_VERSION);
                release.setString(2, "1".repeat(64));
                release.setString(3, "2".repeat(64));
                release.setString(4, "3".repeat(64));
                release.executeUpdate();
            }
            try (PreparedStatement product = connection.prepareStatement(
                    "INSERT INTO demo_product_catalog"
                            + " (catalog_key, catalog_version, product_code, product_name, family, product_type,"
                            + " focus, risk_level, risk_label, yield_text, term, fee, min_invest, assets,"
                            + " unit_price, aliases_json) VALUES ('DEMO', ?, ?, ?, 'test-family', '基金',"
                            + " '测试主题', 'R2', '中低风险', ?, '一年', '0.1%', '1元', '测试资产', '1.0000', '[]')")) {
                product.setString(1, CATALOG_VERSION);
                product.setString(2, PRODUCT_CODE);
                product.setString(3, PRODUCT_NAME);
                product.setString(4, YIELD_MARKER);
                product.executeUpdate();
            }
        }
        return database;
    }
}
