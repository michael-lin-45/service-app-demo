package com.mobileagent.app.i18n;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 账户展示名投影：库里的中文账户名只作为数据真源，英文轮次按「类型 + 尾号」重建展示名。
 *
 * <p>例：{@code 尾号****1234 储蓄卡} → {@code Debit card ****1234}；中文轮次原样返回，不改库、
 * 不改结构化字段的既有口径。
 */
public final class AccountLabels {

    /** 形如 {@code ****1234} 的尾号掩码；只取脱敏后的数字，避免把完整卡号带进展示层。 */
    private static final Pattern MASKED_TAIL = Pattern.compile("\\*{2,}\\s*(\\d{2,6})");

    private AccountLabels() {
    }

    /** 英文轮次返回可展示的英文名；其它语言或空值原样返回。 */
    public static String display(String rawLabel, String locale) {
        if (rawLabel == null || rawLabel.isBlank() || !AppLocale.isEnglish(locale)) {
            return rawLabel;
        }
        String tail = maskedTail(rawLabel);
        String type = typeLabel(rawLabel);
        return tail == null ? type : type + " " + tail;
    }

    private static String maskedTail(String label) {
        Matcher matcher = MASKED_TAIL.matcher(label);
        return matcher.find() ? "****" + matcher.group(1) : null;
    }

    private static String typeLabel(String label) {
        if (label.contains("信用卡")) return "Credit card";
        if (label.contains("储蓄") || label.contains("借记")) return "Debit card";
        if (label.contains("理财")) return "Wealth account";
        if (label.contains("定期") || label.contains("存款")) return "Savings account";
        return "Account";
    }
}
