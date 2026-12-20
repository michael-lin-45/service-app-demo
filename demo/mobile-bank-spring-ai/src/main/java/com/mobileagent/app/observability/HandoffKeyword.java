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
    private static final String CHINESE_HANDOFF_TARGET =
            "(?:(?:转(?:接)?(?:到|给)?|接入|接通|联系|找|换)?人工(?:客服|服务|坐席)?|转(?:接)?客服)";
    private static final Pattern CHINESE_NON_REQUEST = Pattern.compile(
            "(?:不要|不用|不必|无需|不需要|不想|不愿意|不是要|没说要|拒绝|别|取消|不)"
                    + "(?:再|现在|马上|给我|帮我|替我|把我)*" + CHINESE_HANDOFF_TARGET
                    + "|" + CHINESE_HANDOFF_TARGET + "(?:先)?(?:不需要|不用了?|不要了)"
                    + "|(?:怎么|如何|怎样)(?:才能|可以)?(?:申请)?" + CHINESE_HANDOFF_TARGET
                    + "|人工(?:客服|服务|坐席)(?:的)?"
                    + "(?:工作时间|服务时间|营业时间|在线时间|上班时间|什么时候(?:上班|在线)"
                    + "|几点(?:上班|下班|在线)|联系方式|电话号码|电话|热线|是什么)");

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
        String normalized = CHINESE_NON_REQUEST.matcher(userInput.replaceAll("\\s+", "")).replaceAll("，");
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
