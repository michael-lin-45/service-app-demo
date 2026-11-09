package com.mobileagent.app.i18n;

import com.mobileagent.app.mock.ProductCatalog;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Product identity tokens shared by summary and recommendation guards. */
public final class ProductReferences {
    private ProductReferences() {}
    private static final Pattern TOKEN = Pattern.compile("(?<![A-Za-z0-9_-])[A-Za-z0-9]+(?:[-_][A-Za-z0-9]+)*(?![A-Za-z0-9_-])");
    private static final Pattern MIXED_CODE = Pattern.compile("(?i)[a-z]{1,12}[0-9]{4,}[a-z0-9_-]*");
    private static final Pattern SEPARATED_CODE = Pattern.compile("(?i)[a-z]{2,12}[-_][a-z0-9]+(?:[-_][a-z0-9]+)*");
    private static final Pattern NON_PRODUCT_NUMBER = Pattern.compile("(?i)(?:CNY|USD|EUR|GBP|JPY|HKD|RMB|CSI|HS|SP|NASDAQ|SSE)[0-9]+(?:[a-z]*)?");
    private static final Pattern EXPLICIT_PRODUCT_CONTEXT = Pattern.compile(
            "(?is).*(?:(?:product|fund)\\s+(?:code|id)|(?:产品|基金)(?:代码|编码))\\s*[:=#]?\\s*[`'\"]?\\s*$");
    private static final Pattern CONTEXTUAL_CODE = Pattern.compile(
            "(?i)(?:[a-z]{1,32}|[a-z]{1,12}[0-9]+[a-z0-9_-]*|[0-9]{4,12}|[a-z][a-z0-9]*(?:[-_][a-z0-9]+)+)");
    private static final Set<String> ORDINARY_COMPOUNDS = Set.of("MEDIUM-LOW", "MEDIUM-HIGH", "SHORT-TERM",
            "LONG-TERM", "MID-TERM", "NEW-ENERGY", "YEAR-ON-YEAR", "LOW-RISK", "HIGH-RISK", "RISK-FREE",
            "REAL-TIME", "READ-ONLY", "FIXED-INCOME", "MONEY-MARKET", "EXCHANGE-TRADED", "NON-GUARANTEED");
    /** Grammatical connectors, not a financial-term allowlist. */
    private static final Set<String> CONNECTORS = Set.of(
            "A", "AN", "AND", "AT", "BY", "FOR", "IN", "OF", "ON", "OR", "THE", "TO");
    private static final Set<String> CATALOG_CODES = ProductCatalog.all().stream()
            .map(p -> normalizeCode(p.code())).collect(java.util.stream.Collectors.toUnmodifiableSet());

    public static Set<String> references(String text) {
        Set<String> references = new HashSet<>();
        String normalizedText = normalizeSeparators(text);
        var matcher = TOKEN.matcher(normalizedText);
        while (matcher.find()) {
            String token = matcher.group();
            String normalized = normalizeCode(token);
            if (NON_PRODUCT_NUMBER.matcher(token).matches()) continue;
            boolean contextual = CONTEXTUAL_CODE.matcher(token).matches()
                    && EXPLICIT_PRODUCT_CONTEXT.matcher(normalizedText.substring(Math.max(0, matcher.start()-60), matcher.start())).matches();
            if (CATALOG_CODES.contains(normalized) || MIXED_CODE.matcher(token).matches() || contextual
                    || separatedProductCode(token)) references.add(normalized);
        }
        return references;
    }

    /** Digit-bearing or abbreviation-shaped compounds. Longer alphabetic phrases are not codes. */
    private static boolean separatedProductCode(String token) {
        if (!SEPARATED_CODE.matcher(token).matches()) return false;
        String normalized = normalizeCode(token);
        if (ORDINARY_COMPOUNDS.contains(normalized)) return false;
        if (token.chars().anyMatch(Character::isDigit)) return true;
        for (String segment : normalized.split("-")) {
            if (segment.length() <= 2 && !CONNECTORS.contains(segment)) return true;
        }
        return false;
    }

    private static String normalizeSeparators(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("[\u2010-\u2015\u2212]", "-");
    }

    private static String normalizeCode(String text) {
        return normalizeSeparators(text).replace('_', '-').toUpperCase(Locale.ROOT);
    }
}
