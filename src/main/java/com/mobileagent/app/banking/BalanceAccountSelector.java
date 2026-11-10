package com.mobileagent.app.banking;

import java.util.regex.Pattern;

/** Identifies unsupported balance selectors without trusting model rewrites as source attribution. */
public final class BalanceAccountSelector {
    public static final String INTENT = "BILL_ACCOUNT_QUERY";
    public static final String REASON = "UNSUPPORTED_ACCOUNT";
    public static final String MESSAGE_KEY = "error.account.unsupported";

    private static final Pattern EXPLICIT = Pattern.compile(
            "(?<![A-Z0-9_])ACC_[A-Z0-9_-]+|(?:尾号|卡号|账户号|账号|account\\s+(?:number|no\\.?|id)|card\\s+(?:number|no\\.?|id)"
                    + "|ending\\s+(?:in|with))\\s*[:：#]?\\s*[A-Z0-9*]|(?<!\\d)\\d{13,19}(?!\\d)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern STEP_BOUNDARY = Pattern.compile(
            "[;；。!?！？\\r\\n]+|然后|随后|接着|另外|同时|\\b(?:and then|then|also)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern CURRENT_BALANCE = Pattern.compile(
            "(?:我的|本人(?:的)?|当前(?:的)?|我名下(?:的)?)(?:账户|储蓄卡|借记卡)?的?(?:可用)?余额"
                    + "|\\b(?:my|current)(?:\\s+(?:current|account|available))*\\s+balance\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BALANCE_WORD = Pattern.compile("余额|\\bbalance\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRANSFER_ACTION = Pattern.compile(
            "转账|转给|汇款|\\b(?:transfer|remit)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRANSFER_FIELD = Pattern.compile(
            "备注(?:写入|写|填入|填|为|[:：])|收款(?:人|账户|账号)|转给|汇款给|\\b(?:memo|recipient|beneficiary|to account)\\b",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern TRANSFER_VALUE_PREFIX = Pattern.compile(
            "\\s*[:：#]?\\s*(?:(?:balance|账号|账户号|尾号)\\s*[:：#]?\\s*)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRANSFER_VALUE_SUFFIX = Pattern.compile("[\\s,，。.!！?？]*");
    private static final Pattern NEGATED_TRANSFER = Pattern.compile(
            "(?:不要|不用|别|不必|取消)(?:再)?(?:转账|转给|汇款)|\\b(?:don't|do not|cancel)\\s+(?:the\\s+)?(?:transfer|remit)\\b",
            Pattern.CASE_INSENSITIVE);

    private BalanceAccountSelector() { }

    public static boolean hasExplicitSelection(String input) {
        return input != null && EXPLICIT.matcher(input).find();
    }

    public static boolean rejectsOrchestratedBalance(String original, String currentTurn, String stepInput) {
        return rejects(original, stepInput)
                || (currentTurn != null && !currentTurn.isBlank() && !currentTurn.equals(original)
                        && rejects(currentTurn, null));
    }

    private static boolean rejects(String original, String toolInput) {
        if (original == null || original.isBlank() || hasExplicitSelection(toolInput)) {
            return true;
        }
        if (!hasExplicitSelection(original)) {
            return false;
        }

        boolean currentBalanceIsExplicit = false;
        for (String clause : STEP_BOUNDARY.split(original)) {
            var selectors = EXPLICIT.matcher(clause);
            if (!selectors.find()) {
                currentBalanceIsExplicit |= CURRENT_BALANCE.matcher(clause).find();
                continue;
            }
            // A deliberately narrow exemption: one bounded value in an identifiable transfer field.
            // A second selector, trailing instruction, or free text before it leaves ownership ambiguous.
            String beforeSelector = clause.substring(0, selectors.start());
            String afterSelector = clause.substring(selectors.end());
            var field = TRANSFER_FIELD.matcher(beforeSelector);
            if (!field.find() || BALANCE_WORD.matcher(beforeSelector.substring(0, field.start())).find()
                    || !TRANSFER_ACTION.matcher(clause.substring(0, field.end())).find()
                    || NEGATED_TRANSFER.matcher(beforeSelector).find()
                    || !TRANSFER_VALUE_PREFIX.matcher(beforeSelector.substring(field.end())).matches()
                    || !TRANSFER_VALUE_SUFFIX.matcher(afterSelector).matches()
                    || selectors.find()) {
                return true;
            }
        }
        return !currentBalanceIsExplicit;
    }
}
