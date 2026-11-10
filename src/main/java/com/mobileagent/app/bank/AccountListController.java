package com.mobileagent.app.bank;

import com.mobileagent.app.banking.AccountSourceUnavailableException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 前端账户卡取数契约：{@code GET /api/bank/accounts}（与前端 {@code VITE_API_PATH} 同源）。
 *
 * <ul>
 *   <li>200：正常契约（{@code account-list/v1}）；客户确实没有 ACTIVE 账户时也是 200 + 空列表；</li>
 *   <li>400：未取得可信客户身份（{@code CUSTOMER_IDENTITY_MISSING}）；</li>
 *   <li>503：账户数据源不可达（{@code ACCOUNT_SOURCE_UNAVAILABLE}），不得以空列表冒充「无账户」。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/bank")
public class AccountListController {

    private final AccountListService accountListService;

    public AccountListController(AccountListService accountListService) {
        this.accountListService = accountListService;
    }

    @GetMapping("/accounts")
    public ResponseEntity<Object> accounts() {
        String customerId = accountListService.currentCustomerId();
        if (customerId.isEmpty()) {
            return ResponseEntity.badRequest().body(AccountListService.error(
                    null, "CUSTOMER_IDENTITY_MISSING", "未取得可信客户身份"));
        }
        try {
            return ResponseEntity.ok(accountListService.list());
        } catch (AccountSourceUnavailableException unavailable) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(AccountListService.error(
                    customerId, "ACCOUNT_SOURCE_UNAVAILABLE", "账户数据源不可达（customer_account 未接入）"));
        }
    }
}
