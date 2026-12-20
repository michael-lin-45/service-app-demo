package com.mobileagent.app.bank;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.mobileagent.app.banking.AccountSourceUnavailableException;
import com.mobileagent.app.mock.AccountTruthProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * 账户列表契约（{@code account-list/v1}）组装。
 *
 * <p>数据来源与 {@link AccountTruthProvider} 完全相同：同一客户身份（配置项
 * {@code banking.customer.customer-id}）、同一份库文件、同一张 {@code customer_account} 表；
 * 不新建数据源、不读取请求体里的 {@code userId}。</p>
 *
 * <p>汇总（{@code summary.availableTotal}）必须由后端计算：按当前客户、响应币种与纳入范围
 * （全部 ACTIVE 账户）累加，前端不得自行求和。</p>
 *
 * <p><b>金额序列化</b>：前端 {@code account-list/v1} 契约要求 decimal string
 * （{@code "85300.50"}），因此两个金额字段用 {@link ToStringSerializer} 输出。
 * 计算始终走 {@link BigDecimal}，并按 {@link #MONEY_SCALE} 显式 {@code setScale}，
 * 不经过 double、不在 DTO 层做隐式舍入。</p>
 */
@Service
public class AccountListService {

    public static final String CONTRACT_VERSION = "account-list/v1";
    public static final String SCOPE = "ALL_ACTIVE_ACCOUNTS";
    public static final String COMPUTED_BY = "backend";
    private static final String FALLBACK_CURRENCY = "CNY";

    /**
     * 金额标度与溢出策略：库值按两位小数显式四舍五入（{@code HALF_UP}）。
     * 当前真库 {@code balance} 均为两位小数，此策略只用于防御超出两位的脏数据，
     * 且由服务层显式执行，序列化层不做任何隐式转换。
     */
    private static final int MONEY_SCALE = 2;
    private static final RoundingMode MONEY_ROUNDING = RoundingMode.HALF_UP;

    /** 数据源没有的字段：只声明未接入，不返回 0 或占位数字。 */
    private static final List<Unsupported> UNSUPPORTED = List.of(
            new Unsupported("holdings", "NOT_CONNECTED", "customer_account 无持仓表"),
            new Unsupported("frozenAmount", "NOT_CONNECTED", "customer_account 无冻结金额列"),
            new Unsupported("totalAssets", "NOT_CONNECTED", "按当前口径不展示、未接入"));

    private final String customerId;

    public AccountListService(@Value("${banking.customer.customer-id:}") String customerId) {
        this.customerId = customerId == null ? "" : customerId.trim();
    }

    /** 当前可信客户身份；为空表示未取得身份。 */
    public String currentCustomerId() {
        return customerId;
    }

    /**
     * @throws AccountSourceUnavailableException 库不可达（路径未配置/文件缺失/连接或查询失败）
     */
    public AccountListResponse list() {
        if (customerId.isEmpty()) {
            throw new AccountSourceUnavailableException("未取得可信客户身份");
        }
        List<AccountTruthProvider.AccountRow> rows = AccountTruthProvider.activeAccounts(customerId);

        String currency = resolveCurrency(rows);
        List<AccountItem> accounts = new ArrayList<>(rows.size());
        BigDecimal availableTotal = BigDecimal.ZERO.setScale(MONEY_SCALE, MONEY_ROUNDING);
        for (AccountTruthProvider.AccountRow row : rows) {
            BigDecimal balance = row.availableBalance();
            if (balance == null) {
                throw new AccountSourceUnavailableException("账户余额缺失（customer_account.balance 为空）");
            }
            BigDecimal scaled = balance.setScale(MONEY_SCALE, MONEY_ROUNDING);
            accounts.add(new AccountItem(row.accountId(), row.type(), row.label(), row.last4(),
                    row.currency(), scaled, row.isDefault()));
            if (currency.equals(row.currency())) {
                availableTotal = availableTotal.add(scaled);
            }
        }

        return new AccountListResponse(CONTRACT_VERSION, customerId, SCOPE, currency, AccountTruthProvider.asOf(),
                accounts, new Summary(accounts.size(), availableTotal, COMPUTED_BY), UNSUPPORTED);
    }

    /** 错误响应体（400/503 共用）。 */
    public static ErrorResponse error(String customerId, String code, String message) {
        return new ErrorResponse(CONTRACT_VERSION, customerId, new ErrorDetail(code, message));
    }

    private static String resolveCurrency(List<AccountTruthProvider.AccountRow> rows) {
        for (AccountTruthProvider.AccountRow row : rows) {
            if (AccountTruthProvider.DEMO_DEFAULT_ACCOUNT_ID.equals(row.accountId()) && row.currency() != null) {
                return row.currency();
            }
        }
        for (AccountTruthProvider.AccountRow row : rows) {
            if (row.currency() != null && !row.currency().isBlank()) {
                return row.currency();
            }
        }
        return FALLBACK_CURRENCY;
    }

    public record AccountListResponse(String contractVersion, String customerId, String scope, String currency,
                                      String asOf, List<AccountItem> accounts, Summary summary,
                                      List<Unsupported> unsupported) { }

    public record AccountItem(String accountId, String type, String label, String last4, String currency,
                              @JsonSerialize(using = ToStringSerializer.class) BigDecimal availableBalance,
                              boolean isDefault) { }

    public record Summary(int accountCount,
                          @JsonSerialize(using = ToStringSerializer.class) BigDecimal availableTotal,
                          String computedBy) { }

    public record Unsupported(String field, String status, String reason) { }

    public record ErrorResponse(String contractVersion, String customerId, ErrorDetail error) { }

    public record ErrorDetail(String code, String message) { }
}
