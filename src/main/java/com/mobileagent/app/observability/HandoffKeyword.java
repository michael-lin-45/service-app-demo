package com.mobileagent.app.observability;

/**
 * First-cut BUS-001 trigger: a user message containing 转人工 is treated as
 * an explicit request to reach human customer service.
 */
public final class HandoffKeyword {

    public static final String HANDSHAKE_REPLY =
            "您需要转接人工客服吗？请稍等，我为您接入客服人员。如果有其他问题也可以直接告诉我哦~";

    private HandoffKeyword() {
    }

    public static boolean matches(String userInput) {
        return userInput != null && userInput.contains("转人工");
    }
}
