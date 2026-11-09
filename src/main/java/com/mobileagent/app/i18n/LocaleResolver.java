package com.mobileagent.app.i18n;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 请求语言优先级：有效 body locale &gt; 会话偏好 &gt; Accept-Language &gt; zh-CN。
 * 无效值视为缺省，不拼进资源路径。
 */
public final class LocaleResolver {

    private LocaleResolver() {
    }

    public static String resolve(String requested, String sessionPreference, String acceptLanguage) {
        String fromRequest = AppLocale.canonicalize(requested);
        if (fromRequest != null) {
            return fromRequest;
        }
        String fromSession = AppLocale.canonicalize(sessionPreference);
        if (fromSession != null) {
            return fromSession;
        }
        String fromHeader = matchAcceptLanguage(acceptLanguage);
        if (fromHeader != null) {
            return fromHeader;
        }
        return AppLocale.ZH;
    }

    public static String matchAcceptLanguage(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        List<Candidate> candidates = new ArrayList<>();
        String[] parts = header.split(",");
        for (String part : parts) {
            if (part == null || part.isBlank()) {
                continue;
            }
            String[] bits = part.trim().split(";");
            String tag = bits[0].trim();
            double quality = 1.0d;
            for (int i = 1; i < bits.length; i++) {
                String item = bits[i].trim();
                if (item.startsWith("q=")) {
                    try {
                        quality = Double.parseDouble(item.substring(2));
                    } catch (NumberFormatException ignored) {
                        quality = 0d;
                    }
                }
            }
            String canonical = AppLocale.canonicalize(tag);
            if (canonical != null && quality > 0d) {
                candidates.add(new Candidate(canonical, quality));
            }
        }
        candidates.sort(Comparator.comparingDouble((Candidate c) -> c.quality).reversed());
        return candidates.isEmpty() ? null : candidates.get(0).locale;
    }

    private record Candidate(String locale, double quality) {
    }

    public static String languageTag(String raw) {
        return AppLocale.orDefault(raw).toLowerCase(Locale.ROOT);
    }
}
