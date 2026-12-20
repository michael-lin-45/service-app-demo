package com.mobilebank.memory.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MemorySqliteDirectoryTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void rawSqliteOpenFailsWhenParentDirectoryIsMissing() {
        Path database = temporaryDirectory.resolve("missing-parent/nested/memory.db");
        var rawDataSource = new org.sqlite.SQLiteDataSource();
        rawDataSource.setUrl("jdbc:sqlite:" + database);

        assertThatThrownBy(rawDataSource::getConnection)
                .isInstanceOf(java.sql.SQLException.class);
        assertThat(Files.exists(database.getParent())).isFalse();
    }

    @Test
    void createsMissingParentBeforeReturningSqliteDataSource() throws Exception {
        Path database = temporaryDirectory.resolve("new-parent/nested/memory.db");
        MemoryProperties properties = new MemoryProperties();
        properties.getSqlite().setUrl("jdbc:sqlite:" + database);

        var dataSource = new MemoryAutoConfiguration.DatabaseColdRepositoryConfig()
                .memorySqliteDataSource(properties);

        assertThat(Files.isDirectory(database.getParent())).isTrue();
        try (var connection = dataSource.getConnection()) {
            assertThat(connection.isValid(1)).isTrue();
        }
        assertThat(Files.isRegularFile(database)).isTrue();
    }
}
