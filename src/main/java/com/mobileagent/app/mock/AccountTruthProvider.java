package com.mobileagent.app.mock;

import com.mobileagent.app.banking.AccountSourceUnavailableException;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 账户事实的唯一来源：以**文件级只读**方式打开两栈共用的同一份 SQLite 库
 * （{@code scripts/wealth/db/customer_risk.db}）里的 {@code customer_account} 表。
 *
 * <p>取值口径（由 DB 现有列决定，不做推算）：</p>
 * <ul>
 *   <li>可用余额 = {@code customer_account.balance}（该库没有 available_balance 列）；</li>
 *   <li>冻结金额无对应列，{@code AccountFacts.frozenAmount()} 恒为 {@code null}；</li>
 *   <li>持仓无对应表，{@code AccountFacts.holdings()} 恒为空列表。</li>
 * </ul>
 *
 * <p>库路径来源（均不含凭据，前者优先级更高）：</p>
 * <ol>
 *   <li>系统属性 {@link #DB_PROPERTY}；</li>
 *   <li>环境变量 {@link #DB_ENV}；</li>
 *   <li>开发期兜底：从 {@code user.dir} 向上最多 4 层找 {@code scripts/wealth/db/customer_risk.db}。</li>
 * </ol>
 * 前两者中任一被显式配置时，它就是唯一权威路径：文件不存在直接按不可用处理，**不再回落到自动发现**，
 * 避免跨工作树各读一份副本。自动发现命中会打 {@code WARN} 并标记 {@code AUTO_DISCOVERED}，
 * 不得用于正式双栈。
 *
 * <p>只读语义：用 {@link SQLiteOpenMode#READONLY} 生成连接属性（文件级只读），再叠加
 * {@code PRAGMA query_only=ON} 作第二层；写入会以 {@code SQLITE_READONLY} 失败。</p>
 *
 * <p>账户归属：所有查询都必须显式带 {@code customer_id}，查不到即返回不可用，
 * 绝不跨客户回退（真库里多条 {@code is_default=1} 属于不同客户）。</p>
 */
@Slf4j
public final class AccountTruthProvider {

    public static final String DB_PROPERTY = "workflow.bank.account.db";
    public static final String DB_ENV = "WORKFLOW_BANK_ACCOUNT_DB";

    /** 路径来源标签（回执里与 {@link PathSource} 并列输出，说明具体是哪一路配置生效）。 */
    public static final String ORIGIN_COMMAND_LINE = "COMMAND_LINE";
    public static final String ORIGIN_ENVIRONMENT_VARIABLE = "ENVIRONMENT_VARIABLE";
    public static final String ORIGIN_SYSTEM_PROPERTY = "SYSTEM_PROPERTY";
    public static final String ORIGIN_AUTO_DISCOVERY = "AUTO_DISCOVERY";
    public static final String ORIGIN_NONE = "NONE";
    private static final String DEFAULT_RELATIVE = "scripts/wealth/db/customer_risk.db";
    private static final int LOOKUP_DEPTH = 4;
    /**
     * 演示默认账户的 id（身份，不是金额），与 Jiuwen 侧 {@code DEMO_DEFAULT_ACCOUNT_ID} 及前端默认账户一致。
     * 仅作为「当前客户范围内的首选账户」，不参与客户判断。
     */
    public static final String DEMO_DEFAULT_ACCOUNT_ID = "ACC_SHEN_01";

    private static final AtomicBoolean AUTO_DISCOVERY_WARNED = new AtomicBoolean(false);

    /** 由 {@link AccountTruthEnvironmentBinder} 写入的 Spring 侧配置（命令行/环境变量/系统属性均已解析完毕）。 */
    private static volatile ExplicitPath configuredLocation;

    /** 库路径来源。 */
    public enum PathSource {
        /** 显式配置（系统属性/环境变量）。 */
        CONFIGURED,
        /** 开发期自动发现，不得用于正式双栈。 */
        AUTO_DISCOVERED,
        /** 未解析到可用文件。 */
        NONE
    }

    /**
     * 解析结果。{@code path} 为绝对路径；不可用时为 {@code null}，{@code sha256} 为 {@code "-"}。
     * {@code origin} 说明具体配置来源（{@code COMMAND_LINE} / {@code ENVIRONMENT_VARIABLE} /
     * {@code SYSTEM_PROPERTY} / {@code AUTO_DISCOVERY} / {@code NONE}）。
     */
    public record ResolvedLocation(Path path, String sha256, PathSource source, String origin) {

        public boolean available() {
            return path != null;
        }
    }

    /** 一条持仓；当前库无持仓表，保留类型以便建表后直接接入。 */
    public record Holding(String name, BigDecimal amount) { }

    /** 一个可用账户的事实。frozenAmount 与 holdings 是独立语义字段，不与余额混装。 */
    public record AccountFacts(String accountId, String label, BigDecimal availableBalance, String currency,
                               BigDecimal frozenAmount, List<Holding> holdings) { }

    /** 账户列表一行（{@code GET /api/bank/accounts} 的账户项数据源）。 */
    public record AccountRow(String accountId, String type, String label, String last4,
                             BigDecimal availableBalance, String currency, boolean isDefault) { }

    private AccountTruthProvider() { }

    /** @return 当前客户范围内首选账户的事实；库不可达/身份缺失/无可用行时返回 {@code null}。 */
    public static AccountFacts current(String customerId) {
        if (isBlank(customerId)) {
            return null;
        }
        String sql = "SELECT account_id, account_label, balance, currency FROM customer_account"
                + " WHERE status = 'ACTIVE' AND customer_id = ?"
                + " ORDER BY CASE WHEN account_id = ? THEN 0 ELSE 1 END, is_default DESC, account_id"
                + " LIMIT 1";
        AccountRow row = querySingle(sql, statement -> {
            statement.setString(1, customerId.trim());
            statement.setString(2, DEMO_DEFAULT_ACCOUNT_ID);
        });
        if (row == null || row.availableBalance() == null) {
            return null;
        }
        return new AccountFacts(row.accountId(), row.label(), row.availableBalance(), row.currency(), null, List.of());
    }

    /** @return 同时匹配客户与账户的行；不匹配返回 {@code null}（禁止跨客户）。 */
    public static AccountFacts forAccount(String customerId, String accountId) {
        if (isBlank(customerId) || isBlank(accountId)) {
            return null;
        }
        String sql = "SELECT account_id, account_label, balance, currency FROM customer_account"
                + " WHERE status = 'ACTIVE' AND customer_id = ? AND account_id = ? LIMIT 1";
        AccountRow row = querySingle(sql, statement -> {
            statement.setString(1, customerId.trim());
            statement.setString(2, accountId.trim());
        });
        if (row == null || row.availableBalance() == null) {
            return null;
        }
        return new AccountFacts(row.accountId(), row.label(), row.availableBalance(), row.currency(), null, List.of());
    }

    /**
     * 当前客户的全部 ACTIVE 账户，按 {@code is_default DESC, account_id ASC} 稳定排序。
     *
     * @throws AccountSourceUnavailableException 库路径未配置/文件不存在/连接或查询失败（含缺表缺列）
     */
    public static List<AccountRow> activeAccounts(String customerId) {
        if (isBlank(customerId)) {
            throw new AccountSourceUnavailableException("未取得可信客户身份");
        }
        ResolvedLocation location = resolveLocation();
        if (!location.available()) {
            throw new AccountSourceUnavailableException("账户数据源不可达（customer_account 未接入）");
        }
        String sql = "SELECT account_id, account_type, account_label, account_last4, balance, currency, is_default"
                + " FROM customer_account"
                + " WHERE status = 'ACTIVE' AND customer_id = ?"
                + " ORDER BY is_default DESC, account_id";
        try (Connection connection = openReadOnly(location.path());
             PreparedStatement query = connection.prepareStatement(sql)) {
            query.setString(1, customerId.trim());
            try (ResultSet rows = query.executeQuery()) {
                List<AccountRow> accounts = new ArrayList<>();
                while (rows.next()) {
                    accounts.add(new AccountRow(
                            rows.getString("account_id"),
                            rows.getString("account_type"),
                            rows.getString("account_label"),
                            rows.getString("account_last4"),
                            rows.getBigDecimal("balance"),
                            rows.getString("currency"),
                            rows.getInt("is_default") == 1));
                }
                return accounts;
            }
        } catch (Exception unavailable) {
            log.warn("[AccountTruth] activeAccounts failed: customerId={}, db={}, error={}",
                    customerId, location.path(), unavailable.toString());
            throw new AccountSourceUnavailableException("账户数据源不可达（customer_account 未接入）");
        }
    }

    /**
     * 由 Spring 侧绑定器写入最终配置：命令行 {@code --workflow.bank.account.db=} 优先级最高，
     * 其次是环境变量 {@code WORKFLOW_BANK_ACCOUNT_DB}，最后是系统属性 {@code workflow.bank.account.db}。
     *
     * <p>原始配置值必须是完整绝对路径。相对路径、盘符相对路径（{@code C:foo.db}）、
     * 根相对路径（{@code \foo.db}）及非法路径一律拒绝：判 {@link PathSource#NONE} 且不回落自动发现。
     * 此前先用 {@code toAbsolutePath()} 按 cwd 变换，会让同一份配置在不同工作目录下指向不同库文件。</p>
     *
     * @param rawPath 配置原始值；{@code null}/空白表示未配置
     * @param origin  来源标签，取 {@link #ORIGIN_COMMAND_LINE} 等常量
     */
    public static void configure(String rawPath, String origin) {
        configuredLocation = explicit(rawPath, origin);
    }

    /** 显式配置解析结果：{@code rejected=true} 表示配了但值非法，必须判 NONE 且不自动发现。 */
    private record ExplicitPath(Path path, String origin, boolean rejected) { }

    /** 校验并规范化显式配置：只接受「原始值本身就是绝对路径」，不做 cwd 变换兜底。 */
    private static ExplicitPath explicit(String rawPath, String origin) {
        String label = origin == null || origin.isBlank() ? ORIGIN_NONE : origin;
        if (rawPath == null || rawPath.isBlank()) {
            return new ExplicitPath(null, ORIGIN_NONE, false);
        }
        String trimmed = rawPath.trim();
        Path candidate;
        try {
            candidate = Path.of(trimmed);
        } catch (RuntimeException invalidPath) {
            log.warn("[AccountTruth] 拒绝非法显式库路径：value={} origin={} error={}；不回落自动发现",
                    trimmed, label, invalidPath.toString());
            return new ExplicitPath(null, label, true);
        }
        if (!candidate.isAbsolute() || candidate.getRoot() == null) {
            log.warn("[AccountTruth] 拒绝非绝对路径的显式库配置：value={} origin={}；"
                    + "正式双栈须传同一份库的完整绝对路径，不回落自动发现", trimmed, label);
            return new ExplicitPath(null, label, true);
        }
        return new ExplicitPath(candidate.normalize(), label, false);
    }

    private static ExplicitPath resolveExplicit() {
        ExplicitPath configured = configuredLocation;
        if (configured != null && (configured.path() != null || configured.rejected())) {
            return configured;
        }
        // Non-Spring entry points retain environment-variable then JVM-property precedence.
        String environmentVariable = System.getenv(DB_ENV);
        return environmentVariable != null && !environmentVariable.isBlank()
                ? explicit(environmentVariable, ORIGIN_ENVIRONMENT_VARIABLE)
                : explicit(System.getProperty(DB_PROPERTY), ORIGIN_SYSTEM_PROPERTY);
    }

    /** Explicit selection inherited by wealth scripts, including a valid path to a missing file. */
    public static Path explicitPathForWealthScript() {
        ExplicitPath selected = resolveExplicit();
        if (selected.rejected()) {
            throw new IllegalStateException("Invalid explicit account database path");
        }
        return selected.path();
    }

    /** 解析库文件绝对路径与 sha256；每次调用都会按当前配置重新解析。 */
    public static ResolvedLocation resolveLocation() {
        ExplicitPath explicit = resolveExplicit();
        if (explicit.rejected()) {
            return new ResolvedLocation(null, "-", PathSource.NONE, explicit.origin());
        }
        if (explicit.path() != null) {
            Path path = readableFile(explicit.path());
            if (path == null) {
                return new ResolvedLocation(null, "-", PathSource.NONE, explicit.origin());
            }
            return new ResolvedLocation(path, sha256(path), PathSource.CONFIGURED, explicit.origin());
        }
        Path discovered = readableFile(autoDiscover());
        if (discovered == null) {
            return new ResolvedLocation(null, "-", PathSource.NONE, ORIGIN_NONE);
        }
        if (AUTO_DISCOVERY_WARNED.compareAndSet(false, true)) {
            log.warn("[AccountTruth] AUTO_DISCOVERED db={} — 仅供开发期兜底，不得用于正式双栈；"
                    + "正式环境请显式配置 --{} 或 {}。", discovered, DB_PROPERTY, DB_ENV);
        }
        return new ResolvedLocation(discovered, sha256(discovered),
                PathSource.AUTO_DISCOVERED, ORIGIN_AUTO_DISCOVERY);
    }

    private static Path readableFile(Path candidate) {
        if (candidate == null) {
            return null;
        }
        try {
            Path real = candidate.toRealPath();
            return Files.isRegularFile(real) && Files.isReadable(real) ? real : null;
        } catch (IOException unavailable) {
            return null;
        }
    }

    /** 以文件级只读方式打开库，并叠加 {@code PRAGMA query_only=ON}；写入会以 SQLITE_READONLY 失败。 */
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

    /** 读库时刻（ISO-8601 带偏移），供账户列表契约的 {@code asOf} 使用。 */
    public static String asOf() {
        return OffsetDateTime.now().toString();
    }

    // ==================== 内部实现 ====================

    private interface StatementBinder {
        void bind(PreparedStatement statement) throws SQLException;
    }

    private static AccountRow querySingle(String sql, StatementBinder binder) {
        ResolvedLocation location = resolveLocation();
        if (!location.available()) {
            return null;
        }
        try (Connection connection = openReadOnly(location.path());
             PreparedStatement query = connection.prepareStatement(sql)) {
            binder.bind(query);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                return new AccountRow(
                        rows.getString("account_id"),
                        null,
                        rows.getString("account_label"),
                        null,
                        rows.getBigDecimal("balance"),
                        rows.getString("currency"),
                        false);
            }
        } catch (Exception unavailable) {
            log.warn("[AccountTruth] query failed: db={}, error={}", location.path(), unavailable.toString());
            return null;
        }
    }

    private static Path autoDiscover() {
        Path start = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath();
        for (int depth = 0; depth <= LOOKUP_DEPTH && start != null; depth++) {
            Path candidate = start.resolve(DEFAULT_RELATIVE);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
            start = start.getParent();
        }
        return null;
    }

    private static String sha256(Path path) {
        try (InputStream input = Files.newInputStream(path)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception unavailable) {
            log.warn("[AccountTruth] sha256 failed for {}: {}", path, unavailable.toString());
            return "-";
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
