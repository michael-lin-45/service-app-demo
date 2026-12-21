package com.mobileagent.app.mock;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

public final class CatalogDatabase {
    private CatalogDatabase() {}

    public static Connection openReadOnly(Path absolutePath) throws SQLException {
        // xerial 的 open_mode 是 SQLiteOpenMode 位掩码；1 = SQLITE_OPEN_READONLY（文件级只读）。
        // 实测：该模式下 INSERT 抛 SQLITE_READONLY，SELECT 正常。
        // 注意：不要用 SQLiteConfig#setOpenMode，本驱动版本会以 SQLITE_MISUSE 打开失败。
        java.util.Properties properties = new java.util.Properties();
        properties.setProperty("open_mode", "1");
        Connection connection = DriverManager.getConnection(
                "jdbc:sqlite:" + absolutePath.toAbsolutePath().normalize(), properties);
        try (Statement pragma = connection.createStatement()) {
            pragma.execute("PRAGMA query_only = ON");
        } catch (SQLException failed) {
            connection.close();
            throw failed;
        }
        return connection;
    }
}
