package com.mobileagent.app.orchestration.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * 转账金额限额检查 — Phase 1用硬编码值
 * getDailyTransferLimit=500000, getTodayTransferUsed=0
 */
@Slf4j
@Component
public class TransferAmountLimitCheck implements L2SecurityCheck {
    private static final BigDecimal DAILY_LIMIT = new BigDecimal("500000");
    private static final BigDecimal TODAY_USED = BigDecimal.ZERO; // Phase 1: hardcoded

    @Override
    public String getName() { return "TransferAmountLimitCheck"; }

    @Override
    public SecurityCheckResult check(SecurityCheckContext context) {
        if (context.getTransferAmount() == null) {
            return SecurityCheckResult.pass(getName());
        }
        BigDecimal remaining = DAILY_LIMIT.subtract(TODAY_USED);
        if (context.getTransferAmount().compareTo(remaining) > 0) {
            log.warn("[SecurityCheck] Transfer amount {} exceeds remaining daily limit {}",
                context.getTransferAmount(), remaining);
            return SecurityCheckResult.fail(getName(),
                String.format("转账金额%s元超过当日剩余限额%s元", context.getTransferAmount(), remaining),
                "如需提升限额请联系客服");
        }
        return SecurityCheckResult.pass(getName());
    }

    @Override
    public int order() { return 10; }
}
