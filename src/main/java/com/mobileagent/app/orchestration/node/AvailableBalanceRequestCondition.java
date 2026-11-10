package com.mobileagent.app.orchestration.node;

import com.mobileagent.app.orchestration.model.OrchestrationStep;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Binds the supported read-only product condition to the original bank input. */
final class AvailableBalanceRequestCondition {
    private static final String BALANCE = "(?:账户可用余额|可用余额|账户余额|余额|(?:available|account)\\s+balance)";
    private static final String ACTION = "(?:解读|解释|\\b(?:explain|interpret)\\b)";
    private static final String AFTER_CONDITION = "(?:时|的话|的情况下)";
    private static final String CURRENCY = "(?:人民币|美元|欧元|英镑|日元|港元|港币|澳元|加元|新加坡元|韩元"
            + "|US\\s+dollars?|yuan|dollars?|euros?|pounds?|CNY|RMB|USD|EUR|GBP|JPY|HKD|AUD|CAD|SGD|KRW"
            + "|(?-i:[A-Z]{3})|[$€£¥￥])";
    private static final String OPERATOR = "(?:>=|<=|==|>|<|≥|≤|大于等于|小于等于|不小于|不低于|不超过|不大于"
            + "|大于|超过|高于|小于|低于|不足|等于|at\\s+least|at\\s+most|greater\\s+than"
            + "|more\\s+than|less\\s+than|equal\\s+to)";
    private static final String AMOUNT = "(?<op>" + OPERATOR + ")\\s*(?<prefix>" + CURRENCY + ")?\\s*"
            + "(?<number>[+-]?(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.[0-9]+)?)\\s*"
            + "(?<suffix>万元|万|元|" + CURRENCY + ")?";
    private static final Pattern CONDITIONAL_BALANCE = Pattern.compile(
            "(?:只有(?:当)?|仅当|只在|如果|假如|若|当(?!前)|\\b(?:only\\s+)?(?:if|when)\\b)"
                    + "(?=[^\\r\\n。.!?！？;；]{0,80}" + BALANCE + ")", Pattern.CASE_INSENSITIVE);
    private static final Pattern POSTFIX_BALANCE = Pattern.compile(
            "(?:我的|my\\s+|the\\s+)?(?:" + CURRENCY + "\\s*)?(?:总余额|账户总额|总资产|" + BALANCE + ")"
                    + "(?=\\s*(?:is\\s+)?" + OPERATOR + "(?:[.,](?=[0-9])|[^\\r\\n。.,，!?！？;；]){0,80}(?:" + AFTER_CONDITION
                    + "\\s*[,，]?\\s*(?:(?:才|就|则)\\s*)?|(?:才|就|则)\\s*)" + ACTION + ")",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PRODUCT_ACTION = Pattern.compile(ACTION, Pattern.CASE_INSENSITIVE);
    private static final Pattern QUERY_CURRENCY = Pattern.compile(
            "(?:(?<![A-Za-z])(?<before>" + CURRENCY + ")\\s*" + BALANCE
                    + "|" + BALANCE + "\\s+in\\s+(?<after>" + CURRENCY + ")(?![A-Za-z]))", Pattern.CASE_INSENSITIVE);
    private static final Pattern ORIGINAL = Pattern.compile(
            "\\s*(?:我的|my\\s+|the\\s+)?(?<fieldCurrency>" + CURRENCY + ")?\\s*" + BALANCE
                    + "\\s*(?:is\\s+)?" + AMOUNT
                    + "(?=\\s*(?:(?:" + AFTER_CONDITION + "\\s*)?[,，]?\\s*(?:(?:才|就|则)\\s*|then\\s+)?" + ACTION
                    + "|[。.!?！？;；]\\s|[。.!?！？;；]?$))", Pattern.CASE_INSENSITIVE);
    private static final Pattern PLANNED = Pattern.compile(
            "\\s*(?<fieldCurrency>" + CURRENCY + ")?\\s*" + BALANCE
                    + "\\s*" + AMOUNT + "\\s*", Pattern.CASE_INSENSITIVE);

    private AvailableBalanceRequestCondition() { }

    static boolean bind(String request, boolean replanning, List<OrchestrationStep> steps) {
        if (request.isBlank() || !PRODUCT_ACTION.matcher(request).find()) {
            return true;
        }
        Matcher clause = CONDITIONAL_BALANCE.matcher(request);
        boolean hasPrefix = clause.find();
        if (!hasPrefix) {
            clause = POSTFIX_BALANCE.matcher(request);
        }
        if (!hasPrefix && !clause.find()) {
            return true;
        }
        Matcher queryCurrency = QUERY_CURRENCY.matcher(request).region(0, clause.start());
        int comparisonStart = hasPrefix ? clause.end() : clause.start();
        Matcher original = ORIGINAL.matcher(request).region(comparisonStart, request.length());
        if (replanning || clause.find() || !original.lookingAt() || steps.size() != 2) {
            return false;
        }
        if (POSTFIX_BALANCE.matcher(request).region(original.end(), request.length()).find()) {
            return false;
        }
        OrchestrationStep source = steps.get(0);
        OrchestrationStep target = steps.get(1);
        if (!"BILL".equals(source.getDomain()) || !"BILL_ACCOUNT_QUERY".equals(source.getIntent())
                || source.getCondition() != null || hasDependencies(source)
                || !"WEALTH".equals(target.getDomain()) || !"WEALTH_INTERPRET".equals(target.getIntent())
                || !source.getStepId().equals(target.getDependsOnStepIds()) || target.getCondition() == null) {
            return false;
        }
        Matcher planned = PLANNED.matcher(target.getCondition());
        if (!planned.matches()) {
            return false;
        }

        String originalCurrency = currencyOf(original);
        String plannedCurrency = currencyOf(planned);
        if (originalCurrency == null || plannedCurrency == null) {
            return false;
        }
        while (queryCurrency.find()) {
            String before = queryCurrency.group("before");
            String code = currencyCode(before == null ? queryCurrency.group("after") : before);
            if (code == null || (!originalCurrency.isEmpty() && !originalCurrency.equals(code))) {
                return false;
            }
            originalCurrency = code;
        }
        String currency = originalCurrency.isEmpty() ? "CNY" : originalCurrency;
        String operator = operatorOf(original.group("op"));
        BigDecimal threshold = amountOf(original);
        if ((!plannedCurrency.isEmpty() && !currency.equals(plannedCurrency))
                || !operator.equals(operatorOf(planned.group("op")))
                || threshold.compareTo(amountOf(planned)) != 0) {
            return false;
        }
        target.setCondition("available balance" + operator + threshold.stripTrailingZeros().toPlainString() + " " + currency);
        return true;
    }

    private static boolean hasDependencies(OrchestrationStep step) {
        return step.getDependsOnStepIds() != null && !step.getDependsOnStepIds().isBlank();
    }

    private static String currencyOf(Matcher amount) {
        String currency = "";
        for (String group : List.of("fieldCurrency", "prefix", "suffix")) {
            String token = amount.group(group);
            if (token == null || "万".equals(token)) {
                continue;
            }
            String code = currencyCode(token);
            if (code == null || (!currency.isEmpty() && !currency.equals(code))) {
                return null;
            }
            currency = code;
        }
        return currency;
    }

    private static String currencyCode(String token) {
        String normalized = token.toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
        return switch (normalized) {
            case "人民币", "元", "万元", "YUAN", "RMB" -> "CNY";
            case "美元", "US DOLLAR", "US DOLLARS" -> "USD";
            case "欧元", "EURO", "EUROS", "€" -> "EUR";
            case "英镑", "£" -> "GBP";
            case "日元" -> "JPY";
            case "港元", "港币" -> "HKD";
            case "澳元" -> "AUD";
            case "加元" -> "CAD";
            case "新加坡元" -> "SGD";
            case "韩元" -> "KRW";
            default -> normalized.matches("[A-Z]{3}") ? normalized : null;
        };
    }

    private static BigDecimal amountOf(Matcher amount) {
        BigDecimal value = new BigDecimal(amount.group("number").replace(",", ""));
        String unit = amount.group("suffix");
        return "万".equals(unit) || "万元".equals(unit) ? value.movePointRight(4) : value;
    }

    private static String operatorOf(String operator) {
        return switch (operator.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ")) {
            case "≥", "大于等于", "不小于", "不低于", "at least" -> ">=";
            case "≤", "小于等于", "不超过", "不大于", "at most" -> "<=";
            case "大于", "超过", "高于", "greater than", "more than" -> ">";
            case "小于", "低于", "不足", "less than" -> "<";
            case "等于", "equal to" -> "==";
            default -> operator;
        };
    }
}
