/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 前端账户卡取数契约：{@code GET /api/bank/accounts}（{@code account-list/v1}）。
 *
 * <p>与 Spring 侧已实现契约对等：同一客户身份、同一份库、同一张 {@code customer_account} 表；
 * 取数只走 {@link AccountTruthProvider#accounts()} 这一条读取路径（与余额工具同源），
 * 不新建数据源，也不信任请求体里的客户标识。</p>
 *
 * <ul>
 *   <li>200：正常契约；客户确无 ACTIVE 账户时为 200 + 空列表 + {@code "0.00"}；</li>
 *   <li>400：未取得可信客户身份（{@code CUSTOMER_IDENTITY_MISSING}）；</li>
 *   <li>503：账户数据源不可达（{@code ACCOUNT_SOURCE_UNAVAILABLE}），不得用空列表冒充「无账户」。</li>
 * </ul>
 *
 * <p>金额一律为两位小数的十进制字符串（{@code "85300.50"}），由 {@link BigDecimal} 显式
 * {@code setScale(2, HALF_UP)} 后 {@code toPlainString()}，不经过 double。</p>
 *
 * <p>路由：唯一契约路径 {@code /api/bank/accounts}，与 Spring 侧一致。UI 侧已改为固定该路径，
 * 不再从聊天端点推导，因此本控制器只注册这一条路径。</p>
 */
@RestController
public class BankAccountsController {

    static final String CONTRACT_VERSION = "account-list/v1";
    static final String SCOPE = "ALL_ACTIVE_ACCOUNTS";
    static final String COMPUTED_BY = "backend";
    static final String CODE_IDENTITY_MISSING = "CUSTOMER_IDENTITY_MISSING";

    private static final int MONEY_SCALE = 2;
    private static final RoundingMode MONEY_ROUNDING = RoundingMode.HALF_UP;
    private static final String FALLBACK_CURRENCY = "CNY";

    /** 数据源没有的字段：只声明未接入，不返回 0 或占位数字。 */
    private static final List<Map<String, Object>> UNSUPPORTED = List.of(
            unsupported("holdings", "customer_account 无持仓表"),
            unsupported("frozenAmount", "customer_account 无冻结金额列"),
            unsupported("totalAssets", "按当前口径不展示、未接入"));

    @GetMapping("/api/bank/accounts")
    ResponseEntity<Object> accounts() {
        String customerId = AccountTruthProvider.identity();
        if (customerId == null) {
            return ResponseEntity.badRequest().body(error(null, CODE_IDENTITY_MISSING, "未取得可信客户身份"));
        }
        AccountTruthProvider.Listing listing = AccountTruthProvider.accounts();
        if (!listing.ok()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(error(
                    customerId, AccountTruthProvider.CODE_SOURCE_UNAVAILABLE, "账户数据源不可达（customer_account 未接入）"));
        }
        String currency = resolveCurrency(listing.accounts());
        List<Map<String, Object>> accounts = new ArrayList<>(listing.accounts().size());
        BigDecimal availableTotal = BigDecimal.ZERO.setScale(MONEY_SCALE, MONEY_ROUNDING);
        for (AccountTruthProvider.AccountRow row : listing.accounts()) {
            BigDecimal scaled = money(row.availableBalance());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("accountId", row.accountId());
            item.put("type", row.type());
            item.put("label", row.label());
            item.put("last4", row.last4());
            item.put("currency", row.currency());
            item.put("availableBalance", scaled.toPlainString());
            item.put("isDefault", row.isDefault());
            accounts.add(item);
            if (currency.equals(row.currency())) {
                availableTotal = availableTotal.add(scaled);
            }
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("accountCount", accounts.size());
        summary.put("availableTotal", availableTotal.toPlainString());
        summary.put("computedBy", COMPUTED_BY);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("contractVersion", CONTRACT_VERSION);
        body.put("customerId", customerId);
        body.put("scope", SCOPE);
        body.put("currency", currency);
        body.put("asOf", OffsetDateTime.now().toString());
        body.put("accounts", accounts);
        body.put("summary", summary);
        body.put("unsupported", UNSUPPORTED);
        return ResponseEntity.ok(body);
    }

    /** 响应币种：默认账户的币种优先，其次第一条有币种的行，最后 {@value #FALLBACK_CURRENCY}。 */
    private static String resolveCurrency(List<AccountTruthProvider.AccountRow> accounts) {
        String preferredId = AccountTruthProvider.defaultAccountId();
        for (AccountTruthProvider.AccountRow row : accounts) {
            if (preferredId.equals(row.accountId()) && row.currency() != null) {
                return row.currency();
            }
        }
        for (AccountTruthProvider.AccountRow row : accounts) {
            if (row.currency() != null && !row.currency().isBlank()) {
                return row.currency();
            }
        }
        return FALLBACK_CURRENCY;
    }

    private static BigDecimal money(BigDecimal value) {
        return value.setScale(MONEY_SCALE, MONEY_ROUNDING);
    }

    private static Map<String, Object> unsupported(String field, String reason) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("field", field);
        entry.put("status", "NOT_CONNECTED");
        entry.put("reason", reason);
        return entry;
    }

    private static Map<String, Object> error(String customerId, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("contractVersion", CONTRACT_VERSION);
        body.put("customerId", customerId);
        body.put("error", Map.of("code", code, "message", message));
        return body;
    }
}
