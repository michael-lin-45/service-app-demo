package com.mobileagent.app.observability;

import java.util.regex.Pattern;

/**
 * User messages that explicitly express a request to reach human customer
 * service. The matcher is intentionally message-scoped: callers decide how
 * many times a matching message should be recorded.
 */
public final class HandoffKeyword {

    private static final Pattern HANDOFF_PATTERN = Pattern.compile(
            "转人工客服|人工客服|转人工|转客服|人工(?!智能)");
    private static final Pattern ENGLISH_HANDOFF_PATTERN = Pattern.compile(
            "\\b(?:human[\\s-]+(?:agent|service|support)|customer[\\s-]+service|live[\\s-]+agent)\\b",
            Pattern.CASE_INSENSITIVE);

    public static final String HANDSHAKE_REPLY =
            "您需要转接人工客服吗？请稍等，我为您接入客服人员。如果有其他问题也可以直接告诉我哦~";

    private HandoffKeyword() {
    }

    public static boolean matches(String userInput) {
        if (userInput == null || userInput.isBlank()) {
            return false;
        }
        String normalized = userInput.replaceAll("\\s+", "");
        return HANDOFF_PATTERN.matcher(normalized).find()
                || ENGLISH_HANDOFF_PATTERN.matcher(userInput).find();
    }
}
