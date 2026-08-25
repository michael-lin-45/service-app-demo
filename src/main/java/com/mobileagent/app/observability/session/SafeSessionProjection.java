package com.mobileagent.app.observability.session;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class SafeSessionProjection {

    private static final int MAX_LENGTH = 512;
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)(1\\d{10})(?!\\d)");
    private static final Pattern LONG_DIGITS = Pattern.compile("(?<!\\d)(\\d{12,19})(?!\\d)");
    private static final Pattern CONTROL_CHARACTERS = Pattern.compile("[\\p{Cc}&&[^\\r\\n\\t]]");

    private SafeSessionProjection() {
    }

    public static String sanitize(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String sanitized = CONTROL_CHARACTERS.matcher(value).replaceAll(" ");
        sanitized = maskPhones(sanitized);
        sanitized = maskLongNumbers(sanitized);
        if (sanitized.length() > MAX_LENGTH) {
            sanitized = sanitized.substring(0, MAX_LENGTH) + "…";
        }
        return sanitized;
    }

    private static String maskPhones(String input) {
        Matcher matcher = PHONE.matcher(input);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            String phone = matcher.group(1);
            matcher.appendReplacement(
                    result,
                    Matcher.quoteReplacement(phone.substring(0, 3) + "****" + phone.substring(7)));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static String maskLongNumbers(String input) {
        Matcher matcher = LONG_DIGITS.matcher(input);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            String digits = matcher.group(1);
            String masked = "*".repeat(digits.length() - 4) + digits.substring(digits.length() - 4);
            matcher.appendReplacement(result, Matcher.quoteReplacement(masked));
        }
        matcher.appendTail(result);
        return result.toString();
    }
}
