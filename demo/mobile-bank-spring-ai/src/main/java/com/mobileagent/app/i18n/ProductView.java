package com.mobileagent.app.i18n;

import com.mobileagent.app.mock.ProductCatalog;

/**
 * 产品展示出口。code 与原始数值不变，名称和说明按 locale 投影。
 */
public record ProductView(
        String code,
        String name,
        String type,
        String focus,
        String riskLevel,
        String riskLabel,
        String yieldText,
        String term,
        String fee,
        String minInvest,
        String assets,
        String unitPrice,
        boolean demoDollarSymbol) {

    public static ProductView of(ProductCatalog.Product product, String locale) {
        if (product == null) {
            return null;
        }
        if (!AppLocale.isEnglish(locale)) {
            return new ProductView(
                    product.code(),
                    product.name(),
                    product.type(),
                    product.focus(),
                    product.riskLevel(),
                    product.riskLabel(),
                    product.yieldText(),
                    product.term(),
                    product.fee(),
                    product.minInvest(),
                    product.assets(),
                    product.unitPrice(),
                    false);
        }
        String english = ProductEnglishCatalog.nameOf(product.code());
        if (english == null || english.isBlank() || containsCjk(english)) {
            throw new IllegalStateException("Missing pure English name for " + product.code());
        }
        return new ProductView(
                product.code(),
                english,
                DisplayPhrases.type(product.type(), locale),
                DisplayPhrases.focus(product.focus(), locale),
                product.riskLevel(),
                DisplayPhrases.risk(product.riskLabel(), locale),
                DisplayPhrases.yield(product.yieldText(), locale),
                DisplayPhrases.term(product.term(), locale),
                product.fee(),
                DisplayPhrases.minInvest(product.minInvest(), locale),
                DisplayPhrases.assets(product.assets(), locale),
                product.unitPrice(),
                true);
    }

    /** Customer-visible name. Catalog English name wins; otherwise replace known Chinese tokens. */
    public static String customerName(String raw, String locale) {
        if (raw == null || raw.isBlank() || !AppLocale.isEnglish(locale)) {
            return raw;
        }
        var found = ProductCatalog.find(raw);
        if (found.isPresent()) {
            return of(found.get(), locale).name();
        }
        return raw.replace("黄金", "Gold").replaceAll("\\s+", " ").trim();
    }

    public String recommendationLine() {
        ProductCatalog.PurchaseCapability capability = ProductCatalog.capabilityOf(code);
        if (!demoDollarSymbol) {
            return "- " + name + ": 产品代码 " + code + ", 年化收益" + yieldText + ", " + riskLabel + ", " + term
                    + (capability != null
                        ? ", 购买能力 " + capability.code() + "(" + capability.label("zh-CN") + ")"
                        : "");
        }
        return "- " + name + ": Code " + code
                + ", Type " + type
                + ", Catalog focus " + ("All".equals(focus) ? "General (no dedicated theme recorded)" : focus)
                + ", Annualized Return " + yieldText
                + ", " + riskLabel
                + ", " + term
                + (capability != null
                    ? ", Purchase availability " + capability.code() + "(" + capability.label("en-US") + ")"
                    : "");
    }

    private static boolean containsCjk(String text) {
        return text.codePoints().anyMatch(cp -> cp >= 0x4E00 && cp <= 0x9FFF);
    }
}
