package com.mobileagent.app.i18n;

import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.rag.adapter.SharedProductCatalogReader;

import java.util.Collection;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把既有中文推荐文本投影成英文展示。筛选仍使用中文枚举，数值保持原样。
 */
public final class RecommendationProjector {

    private RecommendationProjector() {
    }

    private static final java.util.regex.Pattern PRODUCT_LINE =
            java.util.regex.Pattern.compile("(?m)^- ([^:\\r\\n]+):");
    private static final Pattern PRODUCT_CODE = Pattern.compile("(?:产品代码|Code)\\s+([A-Za-z0-9_-]+)");

    /**
     * 中文推荐行补上目录产品代码，与英文投影的 {@code Code} 字段保持同一身份出口。
     * 名称解析不到目录时原样保留，绝不编造代码。
     */
    public static String withProductCodes(String chineseMessage) {
        var matcher = PRODUCT_LINE.matcher(chineseMessage);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1).trim();
            var product = ProductCatalog.find(name).orElse(null);
            String code = product == null ? null : product.code();
            var capability = product == null ? null : ProductCatalog.capabilityOf(product);
            String prefix = matcher.group()
                    + (code == null ? "" : " 产品代码 " + code + ",")
                    + (capability == null ? ""
                        : " 购买能力 " + capability.code() + "(" + capability.label("zh-CN") + "),");
            matcher.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(prefix));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    public static String project(String chineseMessage, String risk, String type, String area) {
        return project(chineseMessage, risk, type, area, ProductCatalog.all());
    }

    /** Projects recommendation facts from one immutable shared catalog snapshot. */
    public static String projectFromSharedCatalog(
            String message, String risk, String type, String area,
            SharedProductCatalogReader.CatalogSnapshot catalog, String locale) {
        if (catalog == null) {
            throw new IllegalArgumentException("shared catalog snapshot must not be null");
        }
        if (AppLocale.isEnglish(locale)) {
            return project(message, risk, type, area, catalog.products());
        }
        return projectChinese(message, catalog.products());
    }

    /** Resolves a selected recommendation line against the supplied snapshot only. */
    public static ProductCatalog.Product findProductFromLine(
            String line, Collection<ProductCatalog.Product> products) {
        if (line == null || products == null) {
            return null;
        }
        String value = line.strip();
        if (value.startsWith("- ")) {
            value = value.substring(2).strip();
        }
        int colon = value.indexOf(':');
        if (colon < 0) {
            return null;
        }
        String label = value.substring(0, colon).strip();
        String code = null;
        int open = label.lastIndexOf('（');
        if (open >= 0 && label.endsWith("）")) {
            code = label.substring(open + 1, label.length() - 1).strip();
            label = label.substring(0, open).strip();
        }
        if (code == null) {
            Matcher matcher = PRODUCT_CODE.matcher(value.substring(colon + 1));
            if (matcher.find()) {
                code = matcher.group(1);
            }
        }
        if (code != null) {
            String requestedCode = normalize(code);
            var byCode = products.stream()
                    .filter(product -> normalize(product.code()).equals(requestedCode))
                    .findFirst();
            if (byCode.isPresent()) {
                return byCode.get();
            }
        }
        String requestedName = normalize(label);
        return products.stream().filter(product -> normalize(product.name()).equals(requestedName)
                        || product.aliases().stream().anyMatch(alias -> normalize(alias).equals(requestedName)))
                .findFirst().orElse(null);
    }

    private static String project(String chineseMessage, String risk, String type, String area,
                                  Collection<ProductCatalog.Product> products) {
        StringBuilder out = new StringBuilder();
        out.append("Based on your risk preference (").append(DisplayPhrases.riskPreference(risk)).append(")");
        String typeLabel = DisplayPhrases.productTypePreference(type);
        if (!typeLabel.isEmpty()) {
            out.append(", product type (").append(typeLabel).append(")");
        }
        String focusLabel = DisplayPhrases.focusPreference(area);
        if (!focusLabel.isEmpty()) {
            out.append(", focus (").append(focusLabel).append(")");
        }
        out.append(", recommended products:\n");
        int productCount = 0;
        int focusMatches = 0;
        for (String line : chineseMessage.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("- ")) {
                continue;
            }
            int colon = trimmed.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String name = trimmed.substring(2, colon).trim();
            ProductCatalog.Product product = findProductFromLine(trimmed, products);
            if (product == null) {
                throw new IllegalStateException("English projection missed catalog product: " + name);
            }
            out.append(ProductView.of(product, AppLocale.EN).recommendationLine()).append('\n');
            productCount++;
            if (product.focus().equals(area)) focusMatches++;
        }
        if (!focusLabel.isEmpty() && productCount > 0 && focusMatches == 0) {
            out.append("\nNo dedicated products matching the requested focus (").append(focusLabel)
                    .append(") are present in this result. These are broader alternatives, not verified theme exposure. ")
                    .append("Do not describe them as dedicated ").append(focusLabel).append(" products.\n");
        }
        out.append("\nNote: Wealth products involve risk. Past performance does not guarantee future results.");
        return out.toString();
    }

    private static String projectChinese(String message, Collection<ProductCatalog.Product> products) {
        StringBuilder out = new StringBuilder();
        String[] lines = message.split("\\R", -1);
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index];
            if (index > 0) {
                out.append('\n');
            }
            if (!line.startsWith("- ")) {
                out.append(line);
                continue;
            }
            ProductCatalog.Product product = findProductFromLine(line, products);
            if (product == null) {
                throw new IllegalStateException("Shared catalog projection missed recommendation line: " + line);
            }
            out.append(ProductView.of(product, "zh-CN").recommendationLine());
        }
        return out.toString();
    }

    private static String normalize(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }
}
