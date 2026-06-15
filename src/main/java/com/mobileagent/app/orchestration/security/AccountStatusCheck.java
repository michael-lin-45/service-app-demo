package com.mobileagent.app.orchestration.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 账户状态检查 — Phase 1用硬编码值
 * isAccountFrozen=false
 */
@Slf4j
@Component
public class AccountStatusCheck implements L2SecurityCheck {
    @Override
    public String getName() { return "AccountStatusCheck"; }

    @Override
    public SecurityCheckResult check(SecurityCheckContext context) {
        // Phase 1: hardcoded — account is never frozen
        boolean frozen = false;
        if (frozen) {
            log.warn("[SecurityCheck] Account is frozen for session={}", context.getSessionId());
            return SecurityCheckResult.fail(getName(), "账户已冻结，无法执行此操作", "请联系客服解冻账户");
        }
        return SecurityCheckResult.pass(getName());
    }

    @Override
    public int order() { return 5; }  // Run before amount check
}
