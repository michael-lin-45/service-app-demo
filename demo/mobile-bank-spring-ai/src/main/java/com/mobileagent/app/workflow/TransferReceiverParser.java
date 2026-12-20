package com.mobileagent.app.workflow;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * Deterministic fallback for the answer to the transfer receiver question.
 *
 * <p>The model remains the primary extractor. This parser is deliberately
 * narrow: it only turns a short, non-numeric, non-cancellation answer into a
 * receiver when the model returned no receiver.</p>
 */
public final class TransferReceiverParser {

    private static final Pattern NUMERIC_ONLY = Pattern.compile(
            "^[0-9０-９\\s.,，。元块¥￥+\\-]+$");
    private static final Pattern HAS_DIGIT = Pattern.compile(".*[0-9０-９].*");
    private static final Pattern NON_RECEIVER_COMMAND = Pattern.compile(
            ".*(?:转账|转给|金额|备注|用途|余额|账单|理财|基金|股票|贷款|信用卡|查询|查一下|查看|请问|我想|我要|取消|算了|不要|放弃|不转|别转).*");
    private static final Set<String> CANCEL_PHRASES = Set.of(
            "取消", "取消转账", "算了", "不要了", "放弃", "不转了", "别转了", "不用转了");

    private TransferReceiverParser() {
    }

    public static boolean isDirectAnswerToReceiverQuestion(String currentAgent,
                                                            String lastQuestion,
                                                            String userInput) {
        return "TRANSFER".equals(currentAgent)
                && lastQuestion != null
                && lastQuestion.contains("转给谁")
                && fromDirectAnswer(userInput) != null;
    }

    public static String fromDirectAnswer(String rawInput) {
        if (rawInput == null) return null;

        String candidate = rawInput.trim()
                .replaceAll("^[\\s\"“”'‘’「」『』、，。！？!?：:；;]+", "")
                .replaceAll("[\\s\"“”'‘’「」『』、，。！？!?：:；;]+$", "")
                .trim();

        if (candidate.isEmpty() || candidate.length() > 32) return null;
        if (HAS_DIGIT.matcher(candidate).matches()) return null;
        if (NUMERIC_ONLY.matcher(candidate).matches()) return null;
        if (NON_RECEIVER_COMMAND.matcher(candidate).matches()) return null;
        if (CANCEL_PHRASES.contains(candidate)) return null;

        return candidate;
    }
}
