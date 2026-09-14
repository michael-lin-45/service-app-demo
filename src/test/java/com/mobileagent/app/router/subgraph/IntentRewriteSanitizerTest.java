package com.mobileagent.app.router.subgraph;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class IntentRewriteSanitizerTest {

    @Test
    void missingRewriteFallsBackToUserInput() {
        String user = "我要购买稳利宝稳健版，金额10000元";
        assertThat(IntentRewriteSanitizer.usableRewritten(null, user)).isEqualTo(user);
        assertThat(IntentRewriteSanitizer.usableRewritten("无活跃意图，必定为新意图", user)).isEqualTo(user);
    }

    @Test
    void keepsRealRewrite() {
        assertThat(IntentRewriteSanitizer.usableRewritten("购买朝朝盈1000元", "买那个"))
                .isEqualTo("购买朝朝盈1000元");
    }
}
