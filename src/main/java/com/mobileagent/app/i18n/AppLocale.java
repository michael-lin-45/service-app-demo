package com.mobileagent.app.i18n;

import java.util.Locale;

/**
 * 本期只支持 zh-CN 与 en-US。zh-* 归 zh-CN，en-* 归 en-US，其它语言不支持。
 */
public final class AppLocale {

    public static final String ZH = "zh-CN";
    public static final String EN = "en-US";

    private AppLocale() {
    }

    /** 空值返回 null。支持的标签返回规范值，不支持的标签返回 null。 */
    public static String canonicalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String token = raw.trim().replace('_', '-').toLowerCase(Locale.ROOT);
        int semi = token.indexOf(';');
        if (semi >= 0) {
            token = token.substring(0, semi).trim();
        }
        if (token.startsWith("zh")) {
            return ZH;
        }
        if (token.startsWith("en")) {
            return EN;
        }
        return null;
    }

    public static String orDefault(String raw) {
        String canonical = canonicalize(raw);
        return canonical == null ? ZH : canonical;
    }

    public static boolean isEnglish(String raw) {
        return EN.equals(canonicalize(raw));
    }

    public static Locale toLocale(String raw) {
        return isEnglish(raw) ? Locale.US : Locale.SIMPLIFIED_CHINESE;
    }
}
