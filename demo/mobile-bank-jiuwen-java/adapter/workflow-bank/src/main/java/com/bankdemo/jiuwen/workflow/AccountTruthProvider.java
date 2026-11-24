/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Currency;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 账户事实的唯一来源：以文件级只读方式打开两栈共用的 SQLite 库
 * （{@code scripts/wealth/db/customer_risk.db}）里的 {@code customer_account} 表。
 * 这里是「账户与可用余额认 DB」的唯一实现，代码中不再保留任何金额常量。
 *
 * <p>取值口径（DB 现有列决定，不做推算）：</p>
 * <ul>
 *   <li>可用余额 = {@code customer_account.balance}（该库没有 available_balance 列，可用余额即该列）；</li>
 *   <li>冻结金额 = 该库无对应列，卡片不渲染该行；</li>
 *   <li>持仓 = 该库尚无持仓表，待建表后接入。</li>
 * </ul>
 *
 * <p>账户归属：每次查询都带客户条件。指定账户时同时匹配客户与账户；默认账户只在
 * {@code customer_id} 范围内按 {@code is_default/account_id} 选择；查不到返回
 * {@link Status#NO_ACCOUNT}「无可用账户」，绝不跨客户回退。</p>
 *
 * <p>只读方式：连接串用 SQLite 驱动的 {@code ?mode=ro}（文件级只读打开），并实测写入失败；
 * 不再用只禁止写语句的 {@code PRAGMA query_only}。</p>
 *
 * <p>开启方式（后项优先，均不含凭据）。<b>显式配置值必须是原始值即为
 * 完整绝对路径</b>：相对路径与盘符/根相对路径直接判不可用，不按 cwd 变换、不回落自动发现，
 * 保证与 Spring 栈及 Python 子进程读到同一份库：</p>
 * <ol>
 *   <li>缺省：从 {@code user.dir} 向上最多 4 层找 {@code scripts/wealth/db/customer_risk.db}（仅开发期兜底）；</li>
 *   <li>系统属性 {@code workflow.bank.account.db}；</li>
 *   <li>环境变量 {@code WORKFLOW_BANK_ACCOUNT_DB}。</li>
 *   <li>应用命令行参数 {@code --workflow.bank.account.db}。</li>
 * </ol>
 *
 * <p>客户身份同样显式配置：系统属性 {@code workflow.bank.account.customer} 或环境变量
 * {@code WORKFLOW_BANK_ACCOUNT_CUSTOMER}；当前演示客户固定为 {@value #DEMO_CUSTOMER_ID}。
 * 默认账户由 {@code workflow.bank.account.default-account} / {@code WORKFLOW_BANK_ACCOUNT_DEFAULT_ACCOUNT}
 * 指定，缺省 {@value #DEMO_DEFAULT_ACCOUNT_ID}。</p>
 */
final class AccountTruthProvider {

    static final String DB_PROPERTY = "workflow.bank.account.db";
    static final String DB_ENV = "WORKFLOW_BANK_ACCOUNT_DB";
    /** 客户身份（归属条件）；显式写进每一次查询。 */
    static final String CUSTOMER_PROPERTY = "workflow.bank.account.customer";
    static final String CUSTOMER_ENV = "WORKFLOW_BANK_ACCOUNT_CUSTOMER";
    /** 演示身份开关；{@code false} 且未显式配置客户时视为「身份缺失」。 */
    static final String DEMO_IDENTITY_PROPERTY = "workflow.bank.account.demo-identity";
    static final String DEMO_IDENTITY_ENV = "WORKFLOW_BANK_ACCOUNT_DEMO_IDENTITY";
    /** 默认账户身份；只在该客户范围内生效。 */
    static final String DEFAULT_ACCOUNT_PROPERTY = "workflow.bank.account.default-account";
    static final String DEFAULT_ACCOUNT_ENV = "WORKFLOW_BANK_ACCOUNT_DEFAULT_ACCOUNT";

    /** 当前固定演示客户；显式作为查询条件，不做「无主查询」。 */
    static final String DEMO_CUSTOMER_ID = "沈砚";
    /** 演示默认账户 id（身份，不是金额）；缺失或停用时只在该客户范围内回落，不跨客户。 */
    static final String DEMO_DEFAULT_ACCOUNT_ID = "ACC_SHEN_01";

    /** 数据源不可达（库未配置/不存在/驱动或查询失败）。 */
    static final String CODE_SOURCE_UNAVAILABLE = "ACCOUNT_SOURCE_UNAVAILABLE";
    static final String CODE_INVALID_BALANCE = "ACCOUNT_BALANCE_INVALID";
    static final String CODE_INVALID_CURRENCY = "ACCOUNT_CURRENCY_INVALID";
    static final String CODE_CURRENCY_NOT_EVALUABLE = "ACCOUNT_CURRENCY_NOT_EVALUABLE";
    /** 数据源可用但该客户下没有可用账户（含指定账户不属于该客户的情况）。 */
    static final String CODE_NO_ACCOUNT = "ACCOUNT_NO_AVAILABLE";
    static final String CODE_FIXTURE_MISMATCH = "P10_FIXTURE_ACCOUNT_MISMATCH";

    private static final String DEFAULT_RELATIVE = "scripts/wealth/db/customer_risk.db";
    private static final int LOOKUP_DEPTH = 4;
    private static final Pattern TAIL_SELECTOR = Pattern.compile("(?:尾号\\s*)?([0-9]{4})");
    /** 语义等于「当前演示客户的默认账户」的输入别名，不是账户 id。 */
    private static final Set<String> DEFAULT_ALIASES = Set.of("", "当前账户", "默认", "默认账户", "工资卡", "储蓄卡");
    private static volatile String commandLineDb;

    private AccountTruthProvider() { }

    /** 一条持仓；当前库无持仓表，保留类型以便建表后直接接入。 */
    record Holding(String name, BigDecimal amount) { }

    /** 一个可用账户的事实；frozenAmount 与 holdings 是独立语义字段，不再与余额混装。 */
    record AccountFacts(String customerId, String accountId, String label, BigDecimal availableBalance,
                        String currency, BigDecimal frozenAmount, List<Holding> holdings, BigDecimal totalBalance) { }

    /** 账户列表一行（{@code GET /api/bank/accounts} 的账户项数据源）。 */
    record AccountRow(String accountId, String type, String label, String last4, BigDecimal availableBalance,
                      String currency, boolean isDefault, String fixtureTotal) { }

    /** 查询结局：数据源不可用、该客户无可用账户、币种暂不可评估，或命中一条账户事实。 */
    enum Status { OK, NO_ACCOUNT, SOURCE_UNAVAILABLE, NOT_EVALUABLE }

    /**
     * 一次列表查询的结果：客户全部 ACTIVE 账户（可能为空列表）或不可用。
     * 单账户查询与账户列表接口共用这一条读取路径。
     */
    record Listing(Status status, String customerId, List<AccountRow> accounts, String code, String message,
                   String detail) {
        boolean ok() {
            return status == Status.OK;
        }
    }

    /**
     * 一次查询的结果。{@code code} 是透传到业务结果的稳定错误码（成功时为 {@code null}）；
     * {@code message} 面向用户，{@code detail} 只用于日志与测试定位。
     */
    record Lookup(Status status, AccountFacts facts, String code, String message, String detail) {
        boolean ok() {
            return status == Status.OK;
        }
    }

    /**
     * 当前客户的全部 ACTIVE 账户（一条 SQL，按 {@code is_default DESC, account_id} 稳定排序）。
     *
     * <p>这是本类唯一的账户读取路径：{@link #lookup(String, P10FixtureSeam.AccountExpectation)} 与账户列表接口都从这一次查询结果派生，
     * 不再各自拼 SQL，也不存在第二条账户读取实现。</p>
     *
     * @return 查询结局；客户下确无账户时是 {@code OK} + 空列表，数据源问题映射为
     *         {@link Status#SOURCE_UNAVAILABLE}，绝不回落到任何金额常量
     */
    static Listing accounts() {
        return accounts(null);
    }

    private static Listing accounts(P10FixtureSeam.AccountExpectation fixture) {
        String location;
        try {
            location = configuredLocation();
        } catch (RuntimeException invalidConfiguration) {
            return new Listing(Status.SOURCE_UNAVAILABLE, null, List.of(), CODE_SOURCE_UNAVAILABLE,
                    "账户数据源不可用，暂时无法查询余额（账户真源库路径无效）",
                    "configuredLocation=" + configuredLocationHint() + ", error=" + invalidConfiguration.getMessage());
        }
        if (location == null) {
            return new Listing(Status.SOURCE_UNAVAILABLE, null, List.of(), CODE_SOURCE_UNAVAILABLE,
                    "账户数据源不可用，暂时无法查询余额（账户真源库未配置或不存在）",
                    "configuredLocation=" + configuredLocationHint());
        }
        String customer = identity();
        if (customer == null) {
            return new Listing(Status.SOURCE_UNAVAILABLE, null, List.of(), CODE_SOURCE_UNAVAILABLE,
                    "账户数据源不可用，暂时无法查询余额（未取得可信客户身份）",
                    "configuredCustomer=" + configuredCustomerId() + ", location=" + location);
        }
        String fixtureTotal = fixture == null ? "" :
                ", (SELECT MAX(total_balance) FROM p10_fixture_account_total"
                        + " WHERE customer_id = customer_account.customer_id AND account_id = customer_account.account_id"
                        + " HAVING COUNT(*) = 1) AS fixture_total";
        String sql = "SELECT customer_id, account_id, account_type, account_label, account_last4, balance, currency,"
                + " is_default" + fixtureTotal + " FROM customer_account"
                + " WHERE customer_id = ? AND status = 'ACTIVE'"
                + " ORDER BY is_default DESC, account_id";
        try (Connection connection = openReadOnly(location);
             var query = connection.prepareStatement(sql)) {
            if (fixture != null && !Path.of(location).toRealPath().equals(fixture.database())) {
                return new Listing(Status.SOURCE_UNAVAILABLE, customer, List.of(), CODE_FIXTURE_MISMATCH,
                        "账户数据源与只读夹具绑定不符，暂时无法查询余额", "fixture account database mismatch");
            }
            query.setString(1, customer);
            try (ResultSet rows = query.executeQuery()) {
                List<AccountRow> accounts = new java.util.ArrayList<>();
                while (rows.next()) {
                    String rawBalance = rows.getString("balance");
                    BigDecimal balance;
                    try {
                        balance = rawBalance == null ? null : new BigDecimal(rawBalance);
                    } catch (NumberFormatException invalid) {
                        return new Listing(Status.SOURCE_UNAVAILABLE, customer, List.of(), CODE_INVALID_BALANCE,
                                "账户数据源不可用，暂时无法查询余额（账户余额格式无效）",
                                "customer=" + customer + ", accountId=" + rows.getString("account_id"));
                    }
                    if (balance == null) {
                        return new Listing(Status.SOURCE_UNAVAILABLE, customer, List.of(), CODE_INVALID_BALANCE,
                                "账户数据源不可用，暂时无法查询余额（账户余额缺失）",
                                "customer=" + customer + ", accountId=" + rows.getString("account_id"));
                    }
                    String currency = rows.getString("currency");
                    if (!validCurrencyCode(currency)) {
                        return new Listing(Status.SOURCE_UNAVAILABLE, customer, List.of(), CODE_INVALID_CURRENCY,
                                "账户数据源不可用，暂时无法查询余额（账户币种无效）",
                                "customer=" + customer + ", accountId=" + rows.getString("account_id"));
                    }
                    accounts.add(new AccountRow(rows.getString("account_id"), rows.getString("account_type"),
                            rows.getString("account_label"), rows.getString("account_last4"), balance,
                            currency, rows.getInt("is_default") == 1,
                            fixture == null ? null : rows.getString("fixture_total")));
                }
                return new Listing(Status.OK, customer, accounts, null, null, null);
            }
        } catch (IOException | SQLException | RuntimeException failure) {
            return new Listing(Status.SOURCE_UNAVAILABLE, customer, List.of(), CODE_SOURCE_UNAVAILABLE,
                    "账户数据源不可用，暂时无法查询余额，请稍后重试",
                    "location=" + location + ", error=" + failure.getClass().getSimpleName()
                            + (failure.getMessage() == null ? "" : (": " + failure.getMessage())));
        }
    }

    /**
     * 查询当前客户范围内的账户事实。
     *
     * @param requestedAccount 账户别名（当前账户/工资卡/储蓄卡…）、账户 id、label 或尾号；
     *                         为空或别名时取该客户的默认账户
     * @return 查询结局；任何异常都映射为 {@link Status#SOURCE_UNAVAILABLE}，不回落到任何金额常量
     */
    static Lookup lookup(String requestedAccount) {
        return lookup(requestedAccount, null);
    }

    static Lookup lookup(String requestedAccount, P10FixtureSeam.AccountExpectation fixture) {
        Listing listing = accounts(fixture);
        if (!listing.ok()) {
            return new Lookup(listing.status(), null, listing.code(), listing.message(), listing.detail());
        }
        String selector = accountSelector(requestedAccount);
        AccountRow selected = selector == null
                ? preferred(listing.accounts())
                : match(listing.accounts(), selector);
        if (selected == null) {
            return new Lookup(Status.NO_ACCOUNT, null, CODE_NO_ACCOUNT,
                    selector == null
                            ? "无可用账户：当前客户名下没有启用的账户，无法查询余额"
                            : "无可用账户：指定账户不存在、已停用或不属于当前客户，无法查询余额",
                    "customer=" + listing.customerId() + ", selector=" + selector
                            + ", candidates=" + listing.accounts().size());
        }
        BigDecimal total = null;
        BigDecimal available = selected.availableBalance();
        if (fixture != null) {
            try {
                total = selected.fixtureTotal() == null ? null : new BigDecimal(selected.fixtureTotal());
            } catch (NumberFormatException invalid) {
                return fixtureMismatch();
            }
            if (total == null || total.compareTo(fixture.total()) != 0 || available.compareTo(fixture.available()) != 0
                    || !fixture.label().equals(selected.label()) || !fixture.currency().equals(selected.currency())) {
                return fixtureMismatch();
            }
            total = total.setScale(fixture.total().scale());
            available = available.setScale(fixture.available().scale());
        }
        if (!"CNY".equals(selected.currency())) {
            return new Lookup(Status.NOT_EVALUABLE, null, CODE_CURRENCY_NOT_EVALUABLE,
                    "当前仅支持评估人民币（CNY）可用余额；所选账户币种为 " + selected.currency() + "，暂不能按人民币口径判断",
                    "customer=" + listing.customerId() + ", accountId=" + selected.accountId()
                            + ", currency=" + selected.currency());
        }
        return new Lookup(Status.OK, new AccountFacts(listing.customerId(), selected.accountId(), selected.label(),
                available, selected.currency(), null, List.of(), total), null, null, null);
    }

    private static boolean validCurrencyCode(String currency) {
        if (currency == null || !currency.matches("[A-Z]{3}")) {
            return false;
        }
        try {
            return Currency.getInstance(currency) != null;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static Lookup fixtureMismatch() {
        return new Lookup(Status.SOURCE_UNAVAILABLE, null, CODE_FIXTURE_MISMATCH,
                "账户数据与只读夹具不符，暂时无法查询余额", "fixture account facts missing or mismatched");
    }

    /** 默认账户：显式配置的账户 id 在客户范围内优先，否则取该客户 {@code is_default} 行。 */
    private static AccountRow preferred(List<AccountRow> accounts) {
        String preferredId = defaultAccountId();
        for (AccountRow row : accounts) {
            if (row.accountId() != null && row.accountId().equals(preferredId)) {
                return row;
            }
        }
        return accounts.isEmpty() ? null : accounts.get(0);
    }

    /** 指定账户：在该客户候选行中按 id / label / 尾号匹配；都不中则返回 {@code null}（禁止跨客户）。 */
    private static AccountRow match(List<AccountRow> accounts, String selector) {
        for (AccountRow row : accounts) {
            if (selector.equals(row.accountId()) || selector.equals(row.label())) {
                return row;
            }
        }
        var tail = TAIL_SELECTOR.matcher(selector);
        if (!tail.matches()) {
            return null;
        }
        String digits = tail.group(1);
        for (AccountRow row : accounts) {
            if (digits.equals(row.last4())) {
                return row;
            }
        }
        return null;
    }

    /** @return 文件级只读连接（{@code ?mode=ro}），写入必须被 SQLite 拒绝。 */
    static Connection openReadOnly(String location) throws SQLException {
        String uri = Path.of(location).toAbsolutePath().toUri().toASCIIString();
        return DriverManager.getConnection("jdbc:sqlite:" + uri + "?mode=ro");
    }

    /**
     * 当前可信客户身份；身份缺失时为 {@code null}（账户列表接口据此返回 400，绝不用空条件查询）。
     *
     * <p>显式配置优先；未配置时使用固定演示客户。演示身份可用
     * {@code workflow.bank.account.demo-identity=false} / {@code WORKFLOW_BANK_ACCOUNT_DEMO_IDENTITY=false}
     * 关闭，关闭且未显式配置客户即为「身份缺失」。</p>
     */
    static String identity() {
        String configured = configuredCustomerId();
        if (configured != null) {
            return configured;
        }
        return demoIdentityEnabled() ? DEMO_CUSTOMER_ID : null;
    }

    /** @return 显式配置的客户身份；未配置时 {@code null}。 */
    static String configuredCustomerId() {
        return configuredValue(CUSTOMER_PROPERTY, CUSTOMER_ENV);
    }

    /** @return 展示用客户身份；身份缺失时回落到演示客户常量，仅用于文本，不参与查询条件。 */
    static String customerId() {
        String identity = identity();
        return identity == null ? DEMO_CUSTOMER_ID : identity;
    }

    private static boolean demoIdentityEnabled() {
        String configured = configuredValue(DEMO_IDENTITY_PROPERTY, DEMO_IDENTITY_ENV);
        return configured == null || !"false".equalsIgnoreCase(configured);
    }

    static String defaultAccountId() {
        String configured = configuredValue(DEFAULT_ACCOUNT_PROPERTY, DEFAULT_ACCOUNT_ENV);
        return configured == null ? DEMO_DEFAULT_ACCOUNT_ID : configured;
    }

    /** @return 非默认别名时返回待匹配的账户选择符；默认/别名输入返回 {@code null}。 */
    static String accountSelector(String requestedAccount) {
        if (requestedAccount == null) {
            return null;
        }
        String trimmed = requestedAccount.trim();
        if (DEFAULT_ALIASES.contains(trimmed)) {
            return null;
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** @return 只读打开用的库文件绝对路径；解析不到或文件不存在时返回 {@code null}。 */
    static String configuredLocation() {
        String configured = configuredSymbolValue();
        if (configured != null) {
            Path path = Path.of(configured);
            if (!path.isAbsolute() || path.getRoot() == null) {
                // 显式配置必须完整绝对；accounts() 会把它接成 SOURCE_UNAVAILABLE，绝不静默读到另一份库。
                throw new IllegalStateException("账户库路径必须是完整绝对路径：" + configured);
            }
            return Files.isRegularFile(path) ? path.normalize().toAbsolutePath().toString() : null;
        }
        Path start = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath();
        for (int depth = 0; depth <= LOOKUP_DEPTH && start != null; depth++) {
            Path candidate = start.resolve(DEFAULT_RELATIVE);
            if (Files.isRegularFile(candidate)) {
                return candidate.toString();
            }
            start = start.getParent();
        }
        return null;
    }

    /** 诊断用：显式配置值或自动发现结果，不参与取值判定。 */
    private static String configuredLocationHint() {
        String configured = configuredSymbolValue();
        return configured == null ? "auto-discovery(scripts/wealth/db/customer_risk.db)" : configured;
    }

    private static String configuredSymbolValue() {
        String configured = commandLineDb;
        if (configured == null || configured.isBlank()) {
            configured = System.getenv(DB_ENV);
        }
        if (configured == null || configured.isBlank()) {
            configured = System.getProperty(DB_PROPERTY);
        }
        return configured == null || configured.isBlank() ? null : configured.trim();
    }

    static void configureCommandLineDb(String path) {
        commandLineDb = path;
    }

    private static String configuredValue(String property, String environment) {
        String configured = System.getProperty(property);
        if (configured == null || configured.isBlank()) {
            configured = System.getenv(environment);
        }
        return configured == null || configured.isBlank() ? null : configured.trim();
    }

}
