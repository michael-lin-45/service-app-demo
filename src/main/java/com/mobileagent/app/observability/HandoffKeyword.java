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

    private static final String ENGLISH_HANDOFF_TARGET =
            "(?:(?:an?|the)\\s+)?(?:human[\\s-]+(?:agent|service|support)|customer[\\s-]+service|live[\\s-]+agent)";
    private static final String ENGLISH_SPEAK_TO = "(?:speak|talk)\\s+(?:to|with)\\s+";
    private static final String ENGLISH_DESIRE = "(?:i\\s+(?:need|want|would\\s+like)|i['’]d\\s+like)\\s+";
    private static final String ENGLISH_POLITE_START = "\\s*(?:please(?:\\s*,\\s*|\\s+))?";
    private static final String ENGLISH_POLITE_END = "(?:(?:\\s*,\\s*|\\s+)please)?\\s*";
    private static final Pattern ENGLISH_SENTENCE_BOUNDARY = Pattern.compile("[.!?;]+");
    private static final Pattern ENGLISH_HANDOFF_LABEL = Pattern.compile(
            ENGLISH_POLITE_START + ENGLISH_HANDOFF_TARGET
                    + "(?:\\s+(?:and|or)\\s+" + ENGLISH_HANDOFF_TARGET + ")?"
                    + ENGLISH_POLITE_END + "[.!?]*\\s*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ENGLISH_HANDOFF_REQUEST = Pattern.compile(
            ENGLISH_POLITE_START + "(?:" + ENGLISH_DESIRE + "(?:to\\s+" + ENGLISH_SPEAK_TO + ")?"
                    + "|(?:(?:can|could|may)\\s+i\\s+(?:please\\s+)?)?" + ENGLISH_SPEAK_TO
                    + "|(?:(?:can|could|would|will)\\s+you\\s+(?:please\\s+)?)?"
                    + "(?:connect|transfer)\\s+me\\s+to\\s+)" + ENGLISH_HANDOFF_TARGET
                    + "(?:\\s+(?:about|regarding)\\s+\\S.*|\\s+now)?" + ENGLISH_POLITE_END,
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
        if (HANDOFF_PATTERN.matcher(normalized).find()
                || ENGLISH_HANDOFF_LABEL.matcher(userInput).matches()) {
            return true;
        }
        // In a longer message only a complete affirmative request signals a handoff.
        for (String sentence : ENGLISH_SENTENCE_BOUNDARY.split(userInput)) {
            if (ENGLISH_HANDOFF_REQUEST.matcher(sentence).matches()) {
                return true;
            }
        }
        return false;
    }
}
