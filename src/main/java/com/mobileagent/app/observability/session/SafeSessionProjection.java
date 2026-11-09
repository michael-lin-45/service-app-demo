package com.mobileagent.app.observability.session;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class SafeSessionProjection {

    /**
     * 与观测后端契约对齐的投影字段长度上限。
     *
     * <p>后端 {@code SessionEventIngestService.validateCurrentContract} 对 safe_projection 内任何
     * 超过 {@value #MAX_LENGTH} 字符的字符串返回 {@code SAFE_PROJECTION_VALUE_TOO_LONG}，整条事件被判永久失败
     * （HTTP 400 → outbox 直接进 DEAD，不重试），会话与链路随即在观测平台整体丢失。
     * 因此本类输出的字符串长度必须 **≤** {@value #MAX_LENGTH}，而不是上限 + 省略号。
     * 上限由 512 提升到 8192，避免业务事实（金额、产品代码等）在正常长回复中被截断。</p>
     */
    static final int MAX_LENGTH = 8192;

    private static final String ELLIPSIS = "…";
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
            // 0914 修复：原实现 substring(0, MAX_LENGTH) + "…" 会超出上限 1 字符，
            // 导致「回复较长」的每一轮会话事件被 400 拒绝并进 DEAD（长答案会话在观测平台整体消失）。
            sanitized = sanitized.substring(0, MAX_LENGTH - ELLIPSIS.length()) + ELLIPSIS;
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
