package com.mobileagent.app.domain;

import com.mobileagent.app.data.RoutingResolution;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.mobileagent.app.domain.MultiSubAgentDomainService.recoverBalanceShortcut;
import static org.assertj.core.api.Assertions.assertThat;

class BalanceShortcutRoutingTest {
    @Test
    void recoversBothChatViewShortcutsUsingOnlyTheOriginalText() {
        for (String input : List.of("查一下我的账户余额", "What's my balance?")) {
            for (RoutingResolution error : List.of(RoutingResolution.rejected(),
                    RoutingResolution.outOfDomain("UNKNOWN", "previous product"),
                    RoutingResolution.outOfDomain("BILL_ACCOUNT_QUERY", "转账"))) {
                RoutingResolution fixed = recoverBalanceShortcut(input, error, true);
                assertThat(fixed.isResolved()).isTrue();
                assertThat(fixed.isOutOfDomain()).isFalse();
                assertThat(fixed.getIntentName()).isEqualTo("BILL_ACCOUNT_QUERY");
                assertThat(fixed.getRouteType()).isEqualTo("SWITCH");
                assertThat(fixed.getRewrittenInput()).isEqualTo(input);
            }
        }
    }

    @Test
    void neverPromotesSelectorsCompoundOrNegatedRequestsOrOtherContexts() {
        RoutingResolution error = RoutingResolution.outOfDomain("BILL_ACCOUNT_QUERY", "查一下我的账户余额");
        for (String input : List.of("查一下我的账户余额再转账500元", "不要查一下我的账户余额",
                "查一下我的账户余额，尾号1234", "What's my balance? Then buy a fund.", "确认", "")) {
            assertThat(recoverBalanceShortcut(input, error, true)).isSameAs(error);
        }
        assertThat(recoverBalanceShortcut("查一下我的账户余额", error, false)).isSameAs(error);
    }

    @Test
    void preservesCancellationDisambiguationOtherDomainsAndGoodRoutes() {
        for (RoutingResolution result : List.of(RoutingResolution.cancelled(),
                RoutingResolution.disambiguation("which?", List.of("BILL_QUERY")),
                RoutingResolution.outOfDomain("TRANSFER", "transfer"),
                RoutingResolution.resolved("BILL_ACCOUNT_QUERY", "balance", "SWITCH"))) {
            assertThat(recoverBalanceShortcut("查一下我的账户余额", result, true)).isSameAs(result);
        }
    }
}
