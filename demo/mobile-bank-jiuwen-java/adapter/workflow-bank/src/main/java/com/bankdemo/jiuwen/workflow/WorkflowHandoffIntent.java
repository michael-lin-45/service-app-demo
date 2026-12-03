package com.bankdemo.jiuwen.workflow;

import java.util.regex.Pattern;

final class WorkflowHandoffIntent {
    private static final Pattern CHINESE_HANDOFF = Pattern.compile(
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
    private static final String ENGLISH_SERVICE =
            "(?:human[\\s-]+(?:agent|service|support)|customer[\\s-]+service|live[\\s-]+agent)";
    private static final String ENGLISH_TARGET = "(?:(?:an?|the)\\s+)?" + ENGLISH_SERVICE;
    private static final String SPEAK_TO = "(?:speak|talk)\\s+(?:to|with)\\s+";
    private static final String DESIRE = "(?:i\\s+(?:need|want|would\\s+like)|i['’]d\\s+like)\\s+";
    private static final String POLITE_START = "\\s*(?:please(?:\\s*,\\s*|\\s+))?";
    private static final String POLITE_END = "(?:(?:\\s*,\\s*|\\s+)please)?\\s*";
    private static final Pattern SENTENCE_BOUNDARY = Pattern.compile("[.!?;]+");
    private static final Pattern SERVICE_MENTION = Pattern.compile("\\b" + ENGLISH_SERVICE + "\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SERVICE_LABEL = Pattern.compile(
            POLITE_START + ENGLISH_TARGET + "(?:\\s+(?:and|or)\\s+" + ENGLISH_TARGET + ")?"
                    + POLITE_END + "[.!?]*\\s*", Pattern.CASE_INSENSITIVE);
    private static final Pattern SERVICE_REQUEST = Pattern.compile(
            POLITE_START + "(?:" + DESIRE + "(?:to\\s+" + SPEAK_TO + ")?"
                    + "|(?:(?:can|could|may)\\s+i\\s+(?:please\\s+)?)?" + SPEAK_TO
                    + "|(?:(?:can|could|would|will)\\s+you\\s+(?:please\\s+)?)?"
                    + "(?:connect|transfer)\\s+me\\s+to\\s+)" + ENGLISH_TARGET
                    + "(?:\\s+(?:about|regarding)\\s+\\S.*|\\s+now)?" + POLITE_END,
            Pattern.CASE_INSENSITIVE);

    private WorkflowHandoffIntent() {
    }

    static boolean requestsHandoff(String input) {
        if (input == null || input.isBlank()) {
            return false;
        }
        // Use the Spring affirmative-request contract until workflow can consume the canonical matcher artifact.
        if (CHINESE_HANDOFF.matcher(withoutChineseNonRequests(input)).find()
                || SERVICE_LABEL.matcher(input).matches()) {
            return true;
        }
        return SENTENCE_BOUNDARY.splitAsStream(input).anyMatch(sentence -> SERVICE_REQUEST.matcher(sentence).matches());
    }

    static boolean mentionsService(String input) {
        return input != null && (SERVICE_MENTION.matcher(input).find()
                || CHINESE_HANDOFF.matcher(input.replaceAll("\\s+", "")).find());
    }

    static String withoutChineseNonRequests(String input) {
        return CHINESE_NON_REQUEST.matcher(input.replaceAll("\\s+", "")).replaceAll("，");
    }
}
