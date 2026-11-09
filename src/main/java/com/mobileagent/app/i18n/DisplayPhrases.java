package com.mobileagent.app.i18n;

import com.mobileagent.app.mock.ProductCatalog;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Map;

/**
 * 展示格式化。英文产品卡的 $ 只是示例符号，不改变原始金额与币种。
 */
public final class DisplayPhrases {

    private static final Map<String, String> TYPE = Map.of(
            "理财", "Wealth Product",
            "基金", "Fund",
            "股票", "Stock",
            "保险", "Insurance",
            "黄金", "Gold");

    private static final Map<String, String> FOCUS = Map.of(
            "科技", "Technology",
            "新能源", "New Energy",
            "石油", "Oil",
            "消费", "Consumer",
            "医疗", "Healthcare",
            "全部", "All");

    private static final Map<String, String> RISK = Map.of(
            "极低风险", "Very low risk",
            "低风险", "Low risk",
            "中低风险", "Medium-low risk",
            "中风险", "Medium risk",
            "中高风险", "Medium-high risk",
            "高风险", "High risk");

    private static final Map<String, String> TERM = Map.ofEntries(
            Map.entry("锁定6个月", "6-month lockup"),
            Map.entry("锁定1年", "1-year lockup"),
            Map.entry("锁定3个月", "3-month lockup"),
            Map.entry("锁定3年", "3-year lockup"),
            Map.entry("锁定5年", "5-year lockup"),
            Map.entry("灵活申赎", "Flexible subscription and redemption"),
            Map.entry("灵活交易", "Flexible trading"),
            Map.entry("长期持有", "Long-term holding"),
            Map.entry("隔夜", "Overnight"),
            Map.entry("定投", "Regular investment plan"),
            Map.entry("随时申赎", "Redeem anytime"),
            Map.entry("锁定3~6个月", "3-to-6-month lockup"),
            Map.entry("已停售", "Closed to new subscriptions"));

    private static final Map<String, String> ASSETS = Map.ofEntries(
            Map.entry("科技股、可转债", "Technology stocks and convertible bonds"),
            Map.entry("新能源产业链股票、可转债", "New-energy stocks and convertible bonds"),
            Map.entry("权益类资产、混合策略", "Equity assets and a blended strategy"),
            Map.entry("成长型股票", "Growth stocks"),
            Map.entry("科技股、成长股", "Technology and growth stocks"),
            Map.entry("新能源股票", "New-energy stocks"),
            Map.entry("石油石化板块股票", "Oil and petrochemical stocks"),
            Map.entry("成长型股票、混合策略", "Growth stocks and a blended strategy"),
            Map.entry("科技板块龙头股", "Leading technology stocks"),
            Map.entry("新能源板块龙头股", "Leading new-energy stocks"),
            Map.entry("权益类投资账户", "Equity investment account"),
            Map.entry("上海金交所黄金现货合约", "Shanghai Gold Exchange spot contracts"),
            Map.entry("同业存单、短债", "Negotiable certificates of deposit and short-term bonds"),
            Map.entry("股票60%+债券40%", "60% stocks and 40% bonds"),
            Map.entry("科技板块蓝筹债、金融债", "Technology blue-chip bonds and financial bonds"),
            Map.entry("新能源板块信用债、金融债", "New-energy credit bonds and financial bonds"),
            Map.entry("银行存款、国债", "Bank deposits and government bonds"),
            Map.entry("国债、政策性金融债", "Government bonds and policy financial bonds"),
            Map.entry("交易所国债", "Exchange-traded government bonds"),
            Map.entry("货币基金、通知存款", "Money-market funds and call deposits"),
            Map.entry("科技板块信用债", "Technology-sector credit bonds"),
            Map.entry("国债、同业存单", "Government bonds and certificates of deposit"),
            Map.entry("高股息蓝筹股", "High-dividend blue-chip stocks"),
            Map.entry("万能账户、债券", "Universal account and bonds"),
            Map.entry("黄金", "Gold"),
            Map.entry("科技板块混合资产", "Blended technology-sector assets"),
            Map.entry("新能源板块债券、股票", "New-energy bonds and stocks"),
            Map.entry("国债、金融债", "Government bonds and financial bonds"),
            Map.entry("科技板块股票、债券", "Technology stocks and bonds"),
            Map.entry("新能源板块信用债", "New-energy credit bonds"),
            Map.entry("沪深300指数成分股", "CSI 300 constituents"),
            Map.entry("红利股、低波动股票", "Dividend stocks and low-volatility stocks"),
            Map.entry("增额终身寿险账户", "Increasing whole life account"),
            Map.entry("黄金定投", "Regular gold investment"),
            Map.entry("债券70%+股票30%", "70% bonds and 30% stocks"),
            Map.entry("混合类资产", "Blended assets"),
            Map.entry("货币基金、债券", "Money-market funds and bonds"),
            Map.entry("同业存单、央行票据", "Certificates of deposit and central-bank bills"),
            Map.entry("存款、国债", "Deposits and government bonds"),
            Map.entry("国债回购", "Government-bond reverse repo"),
            Map.entry("现金管理类资产（类似货币基金）", "Cash-management assets, similar to a money-market fund"),
            Map.entry("固定收益类资产", "Fixed-income assets"),
            Map.entry("上海金交所实物黄金", "Physical gold on the Shanghai Gold Exchange"),
            Map.entry("科技板块债券+混合资产", "Technology bonds and blended assets"),
            Map.entry("新能源板块债券+混合资产", "New-energy bonds and blended assets"),
            Map.entry("国债、政策性金融债、银行存款", "Government bonds, policy financial bonds, and bank deposits"),
            Map.entry("科技板块债券+股票", "Technology bonds and stocks"),
            Map.entry("新能源板块债券", "New-energy bonds"),
            Map.entry("沪深300成分股", "CSI 300 constituents"),
            Map.entry("高股息低波动股票", "High-dividend low-volatility stocks"),
            Map.entry("债券80%+股票20%", "80% bonds and 20% stocks"),
            Map.entry("债券+混合基金", "Bonds and blended funds"),
            Map.entry("货币市场工具、同业存单", "Money-market instruments and certificates of deposit"),
            Map.entry("蓝筹股+债券", "Blue-chip stocks and bonds"),
            Map.entry("景气行业股票", "Stocks in cyclical industries"),
            Map.entry("白酒板块指数成分股", "Liquor-sector index constituents"),
            Map.entry("多策略私募资产", "Multi-strategy private assets"),
            Map.entry("债券", "Bonds"));

    private DisplayPhrases() {
    }

    public static String type(String raw, String locale) {
        return label(TYPE, raw, locale);
    }

    public static String focus(String raw, String locale) {
        return label(FOCUS, raw, locale);
    }

    public static String risk(String raw, String locale) {
        return label(RISK, raw, locale);
    }

    public static String term(String raw, String locale) {
        return label(TERM, raw, locale);
    }

    public static String assets(String raw, String locale) {
        return label(ASSETS, raw, locale);
    }

    public static String riskPreference(String internal) {
        return switch (internal == null ? "" : internal) {
            case "激进" -> "Aggressive";
            case "保守" -> "Conservative";
            default -> "Balanced";
        };
    }

    /** 风险评估结果内部规范值（保守/稳健/平衡/进取）→ 英文展示值；未知值原样返回。 */
    public static String assessmentRiskLevel(String internal) {
        return switch (internal == null ? "" : internal) {
            case "保守" -> "Conservative";
            case "稳健", "平衡" -> "Balanced";
            case "进取" -> "Aggressive";
            default -> internal == null ? "" : internal;
        };
    }

    /** 投资期限内部规范值 → 英文规范值（中文分支直出原值） */
    public static String horizonPreference(String internal) {
        return switch (internal == null ? "" : internal) {
            case "短期" -> "Short-term";
            case "中期" -> "Medium-term";
            case "长期" -> "Long-term";
            default -> internal == null ? "" : internal;
        };
    }

    public static String productTypePreference(String internal) {
        return "全部".equals(internal) ? "" : type(internal, AppLocale.EN);
    }

    public static String focusPreference(String internal) {
        return "全部".equals(internal) ? "" : focus(internal, AppLocale.EN);
    }

    /** 英文态把“1万 / 1000元”格式化成示例美元，数值不变。 */
    public static String minInvest(String raw, String locale) {
        if (!AppLocale.isEnglish(locale) || raw == null) {
            return raw;
        }
        BigDecimal amount = parseCnyText(raw);
        if (amount == null) {
            return raw;
        }
        return "$" + formatGrouped(amount);
    }

    public static String yield(String raw, String locale) {
        if (!AppLocale.isEnglish(locale) || raw == null) {
            return raw;
        }
        if (raw.contains("未提供年化数值")) {
            return "Accrued daily (demo has no annualized figure)";
        }
        return raw.replace("(浮动)", "(floating)");
    }

    public static String unitPrice(String raw, String locale) {
        if (!AppLocale.isEnglish(locale) || raw == null) {
            return raw;
        }
        return "CNY " + raw + " / unit";
    }

    public static BigDecimal parseCnyText(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.replace(" ", "").replace(",", "");
        try {
            if (text.endsWith("万")) {
                return new BigDecimal(text.substring(0, text.length() - 1)).movePointRight(4);
            }
            if (text.endsWith("元")) {
                return new BigDecimal(text.substring(0, text.length() - 1));
            }
            return new BigDecimal(text);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String formatGrouped(BigDecimal amount) {
        BigDecimal normalized = amount.stripTrailingZeros();
        String plain = normalized.toPlainString();
        boolean negative = plain.startsWith("-");
        String digits = negative ? plain.substring(1) : plain;
        int dot = digits.indexOf('.');
        String whole = dot >= 0 ? digits.substring(0, dot) : digits;
        String fraction = dot >= 0 ? digits.substring(dot) : "";
        StringBuilder grouped = new StringBuilder();
        for (int i = 0; i < whole.length(); i++) {
            if (i > 0 && (whole.length() - i) % 3 == 0) {
                grouped.append(',');
            }
            grouped.append(whole.charAt(i));
        }
        return (negative ? "-" : "") + grouped + fraction;
    }

    private static String label(Map<String, String> dictionary, String raw, String locale) {
        if (!AppLocale.isEnglish(locale) || raw == null) {
            return raw;
        }
        String translated = dictionary.get(raw);
        if (translated != null) {
            return translated;
        }
        // 缺键不再静默：英文轮遇到未登记的展示值，显式上报；严格模式下直接失败。
        String message = "Missing English DisplayPhrases entry for value: " + raw;
        if (Boolean.getBoolean("bank.i18n.display.strict")) {
            throw new IllegalStateException(message);
        }
        log.error("[i18n] {} (falling back to source value, explicitly reported)", message);
        return raw;
    }

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DisplayPhrases.class);

    public static void requireCatalogCoverage(ProductCatalog.Product product) {
        if (AppLocale.isEnglish(AppLocale.EN) && product.assets() != null && !ASSETS.containsKey(product.assets())) {
            throw new IllegalStateException("Missing English assets for " + product.code() + ": " + product.assets());
        }
    }

    public static String languageTag(Locale locale) {
        return locale == null ? AppLocale.ZH : locale.toLanguageTag();
    }
}
