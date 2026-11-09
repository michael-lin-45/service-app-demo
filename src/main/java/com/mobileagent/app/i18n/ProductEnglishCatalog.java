package com.mobileagent.app.i18n;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** 稳定 code → 纯英文产品名。中文规范名保持在 ProductCatalog。 */
public final class ProductEnglishCatalog {

    private static final Map<String, String> NAMES = parse("""
            WL-KJ-JJ=Technology Theme Wealth Product Growth
            WL-XNY-JJ=New Energy Theme Wealth Product
            WL-YX-JJ=Select Wealth Product Growth
            WL-GK-JJ=Aggressive Growth Equity Portfolio
            JJ-KJ-CZ=Technology Growth Fund
            JJ-XNY-JQ=New Energy Growth Fund
            JJ-NY-JX=Energy Select Fund
            JJ-CZ-YX=Growth Select Fund
            GP-KJ-LT=Technology Leaders Portfolio
            GP-XNY-LT=New Energy Leaders Portfolio
            BX-TL-JJ=Investment-linked Insurance Growth
            HJ-ETF-LJ=Gold ETF Feeder
            TLL-JJ=Daily Yield Growth
            HTF-JX=China Universal Select Blend
            WL-KJ-WJ=Technology Blue-chip Steady Bond
            WL-XNY-WJ-BS=New Energy Steady Wealth Product Conservative
            AXB-DQ=Secure Saver Term
            WLB-BB=Steady Gain Capital Protected
            GZ-NHG=Treasury Reverse Repo
            ZZY=Morning Cash Yield
            JJ-KJ-WJ=Technology Steady Bond Fund
            WLB-HB=Steady Gain Money Market Fund
            GP-GX-LC=High Dividend Blue-chip Equity
            BX-NJ-WJ=Annuity Insurance Steady
            HJ-JCJ=Gold Accumulation
            WL-KJ-HH=Technology Steady Blend Wealth Product
            WL-XNY-WJ=New Energy Steady Wealth Product
            WLB-WJ=Steady Gain Balanced
            JJ-KJ-HH=Technology Steady Blend Fund
            JJ-XNY-WJ=New Energy Steady Bond Fund
            JJ-HS300=CSI 300 Index Fund
            GP-HL-DB=Dividend Low-volatility Portfolio
            BX-ZE-SS=Increasing Whole Life Insurance
            HJ-JCJH=Gold Accumulation Plan
            HTF-WJ=China Universal Steady Bond
            YX-A=Select Wealth Portfolio A
            WLB=Steady Gain
            HTF=China Universal
            TTL=Daily Yield
            AXB=Secure Saver
            001051=ChinaAMC Cash Fund
            003171=Penghua Cash Plus Money Market A
            519066=China Universal Blue-chip Steady Blend
            005827=E Fund Blue-chip Select Blend
            002340=ChinaAMC Industry Momentum Blend
            161725=China Merchants CSI Liquor Index LOF
            004854=GF CSI Liquor Index A
            P00001=Private Placement No. 1
            006327=Closed Bond Fund A
            """);

    private ProductEnglishCatalog() {
    }

    private static final Map<String, String> CODE_BY_EXACT_NAME = reverse(NAMES);

    public static String nameOf(String code) {
        if (code == null) {
            return null;
        }
        return NAMES.get(code.trim().toLowerCase(Locale.ROOT));
    }

    public static String codeOfExactName(String normalizedName) {
        if (normalizedName == null || normalizedName.isBlank()) {
            return null;
        }
        return CODE_BY_EXACT_NAME.get(normalizedName);
    }

    public static Map<String, String> names() {
        return NAMES;
    }

    private static Map<String, String> parse(String table) {
        Map<String, String> out = new HashMap<>();
        for (String line : table.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            String code = trimmed.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            String name = trimmed.substring(eq + 1).trim();
            if (out.put(code, name) != null) {
                throw new IllegalStateException("Duplicate English catalog code: " + code);
            }
        }
        return Map.copyOf(out);
    }

    private static Map<String, String> reverse(Map<String, String> names) {
        Map<String, String> out = new HashMap<>();
        for (Map.Entry<String, String> entry : names.entrySet()) {
            String key = entry.getValue().replace("\u3000", "").replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
            if (out.put(key, entry.getKey()) != null) {
                throw new IllegalStateException("Ambiguous English product name: " + entry.getValue());
            }
        }
        return Map.copyOf(out);
    }
}
