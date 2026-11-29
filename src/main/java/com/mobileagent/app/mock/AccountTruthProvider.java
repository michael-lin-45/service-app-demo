package com.mobileagent.app.mock;

import com.mobileagent.app.tools.ScriptProcessSupport;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Properties;

/** Resolves one demo account source for Spring balances and its wealth script subprocesses. */
@Slf4j
public final class AccountTruthProvider {

    public static final String DB_PROPERTY = "workflow.bank.account.db";
    public static final String DB_ENV = "WORKFLOW_BANK_ACCOUNT_DB";
    static final String ORIGIN_COMMAND_LINE = "COMMAND_LINE";
    static final String ORIGIN_ENVIRONMENT_VARIABLE = "ENVIRONMENT_VARIABLE";
    static final String ORIGIN_SYSTEM_PROPERTY = "SYSTEM_PROPERTY";
    static final String ORIGIN_AUTO_DISCOVERY = "AUTO_DISCOVERY";
    static final String ORIGIN_NONE = "NONE";

    private static final Path DEFAULT_RELATIVE = Path.of("scripts", "wealth", "db", "customer_risk.db");
    private static final String DEMO_DEFAULT_ACCOUNT_ID = "ACC_SHEN_01";
    private static volatile ExplicitPath configuredLocation;

    public enum PathSource {
        CONFIGURED, AUTO_DISCOVERED, NONE
    }

    public record ResolvedLocation(Path path, PathSource source, String origin) {
        public boolean available() {
            return path != null;
        }

        public String sha256() {
            if (path == null) {
                return "-";
            }
            try (InputStream input = Files.newInputStream(path)) {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                byte[] buffer = new byte[8192];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
                return HexFormat.of().formatHex(digest.digest());
            } catch (IOException | NoSuchAlgorithmException unavailable) {
                log.warn("[AccountTruth] fingerprint unavailable, origin={}", origin);
                return "-";
            }
        }
    }

    public record AccountFacts(String accountId, String label, BigDecimal availableBalance, String currency) { }

    private record ExplicitPath(Path path, String origin, boolean rejected) { }

    private AccountTruthProvider() { }

    static void configure(String rawPath, String origin) {
        configuredLocation = explicit(rawPath, origin);
    }

    private static ExplicitPath explicit(String rawPath, String origin) {
        if (rawPath == null || rawPath.isBlank()) {
            return new ExplicitPath(null, ORIGIN_NONE, false);
        }
        try {
            Path path = Path.of(rawPath.trim());
            if (path.isAbsolute()) {
                return new ExplicitPath(path.normalize(), origin, false);
            }
        } catch (InvalidPathException unavailable) {
            // An explicit malformed value must not silently select the development database.
        }
        log.warn("[AccountTruth] refusing non-absolute or malformed selection, origin={}", origin);
        return new ExplicitPath(null, origin, true);
    }

    private static ExplicitPath resolveExplicit() {
        ExplicitPath configured = configuredLocation;
        if (configured != null && (configured.path() != null || configured.rejected())) {
            return configured;
        }
        String env = System.getenv(DB_ENV);
        return env != null && !env.isBlank()
                ? explicit(env, ORIGIN_ENVIRONMENT_VARIABLE)
                : explicit(System.getProperty(DB_PROPERTY), ORIGIN_SYSTEM_PROPERTY);
    }

    public static ResolvedLocation resolveLocation() {
        ExplicitPath explicit = resolveExplicit();
        if (explicit.rejected()) {
            return new ResolvedLocation(null, PathSource.NONE, explicit.origin());
        }
        if (explicit.path() != null) {
            Path real = readableFile(explicit.path());
            return new ResolvedLocation(real, real == null ? PathSource.NONE : PathSource.CONFIGURED, explicit.origin());
        }
        Path real = readableFile(ScriptProcessSupport.resolveProjectRoot().resolve(DEFAULT_RELATIVE));
        return real == null
                ? new ResolvedLocation(null, PathSource.NONE, ORIGIN_NONE)
                : new ResolvedLocation(real, PathSource.AUTO_DISCOVERED, ORIGIN_AUTO_DISCOVERY);
    }

    private static Path readableFile(Path candidate) {
        try {
            Path real = candidate.toRealPath();
            return Files.isRegularFile(real) && Files.isReadable(real) ? real : null;
        } catch (IOException unavailable) {
            return null;
        }
    }

    public static AccountFacts current(String customerId) {
        if (customerId == null || customerId.isBlank()) {
            return null;
        }
        ResolvedLocation location = resolveLocation();
        if (!location.available()) {
            return null;
        }
        String sql = "SELECT account_id, account_label, balance, currency FROM customer_account"
                + " WHERE status = 'ACTIVE' AND customer_id = ?"
                + " ORDER BY CASE WHEN account_id = ? THEN 0 ELSE 1 END, is_default DESC, account_id LIMIT 1";
        Properties properties = new Properties();
        properties.setProperty("open_mode", "1");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + location.path(), properties);
             var flags = connection.createStatement();
             var query = connection.prepareStatement(sql)) {
            flags.execute("PRAGMA query_only = ON");
            query.setString(1, customerId.trim());
            query.setString(2, DEMO_DEFAULT_ACCOUNT_ID);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                BigDecimal amount = rows.getBigDecimal("balance");
                String currency = rows.getString("currency");
                return amount == null || currency == null || currency.isBlank() ? null
                        : new AccountFacts(rows.getString("account_id"), rows.getString("account_label"), amount, currency);
            }
        } catch (SQLException unavailable) {
            log.warn("[AccountTruth] could not read account source, origin={}, code={}",
                    location.origin(), unavailable.getErrorCode());
            return null;
        }
    }
}
