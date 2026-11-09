package com.mobileagent.app.i18n;

import com.mobileagent.app.mock.ProductCatalog;

/**
 * 把既有中文推荐文本投影成英文展示。筛选仍使用中文枚举，数值保持原样。
 */
public final class RecommendationProjector {

    private RecommendationProjector() {
    }

    private static final java.util.regex.Pattern PRODUCT_LINE =
            java.util.regex.Pattern.compile("(?m)^- ([^:\\r\\n]+):");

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
            ProductCatalog.Product product = ProductCatalog.find(name).orElse(null);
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
}
