package com.mobileagent.app.observability.session;

import jakarta.annotation.PostConstruct;
import javax.sql.DataSource;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/**
 * DEMO-only convenience initializer for the local session outbox.
 *
 * <p>Production deployments should set {@code observability.session.schema-auto-init=false}
 * and run the versioned DDL through the bank change/migration platform. The initializer detects
 * H2 versus SQLite because the two DEMO/test profiles use different identity-column syntax.</p>
 */
public final class SessionSchemaInitializer {

    private final DataSource dataSource;

    public SessionSchemaInitializer(JdbcTemplate jdbcTemplate) {
        this.dataSource = jdbcTemplate.getDataSource();
    }

    @PostConstruct
    public void initialize() {
        if (dataSource == null) {
            return;
        }
        String database = databaseProduct();
        String script = database.toLowerCase().contains("sqlite")
                ? "db/migration/demo/V001__session_outbox_sqlite.sql"
                : "db/migration/demo/V001__session_outbox.sql";
        new ResourceDatabasePopulator(new ClassPathResource(script)).execute(dataSource);
    }

    private String databaseProduct() {
        try (var connection = dataSource.getConnection()) {
            return connection.getMetaData().getDatabaseProductName();
        } catch (Exception exception) {
            throw new IllegalStateException("Cannot determine observability database dialect", exception);
        }
    }
}
