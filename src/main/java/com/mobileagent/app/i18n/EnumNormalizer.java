package com.mobileagent.app.i18n;

import java.util.Locale;
import java.util.Map;

/** 英文用户说法归一到既有中文业务枚举。未识别时保留原值，不发明新枚举。 */
public final class EnumNormalizer {

    private static final Map<String, String> TYPE = Map.ofEntries(
            Map.entry("wealth", "理财"),
            Map.entry("wealth product", "理财"),
            Map.entry("fund", "基金"),
            Map.entry("funds", "基金"),
            Map.entry("stock", "股票"),
            Map.entry("stocks", "股票"),
            Map.entry("equity", "股票"),
            Map.entry("insurance", "保险"),
            Map.entry("gold", "黄金"),
            Map.entry("all", "全部"));

    private static final Map<String, String> FOCUS = Map.ofEntries(
            Map.entry("technology", "科技"),
            Map.entry("tech", "科技"),
            Map.entry("new energy", "新能源"),
            Map.entry("new-energy", "新能源"),
            Map.entry("oil", "石油"),
            Map.entry("petroleum", "石油"),
            Map.entry("consumer", "消费"),
            Map.entry("healthcare", "医疗"),
            Map.entry("medical", "医疗"),
            Map.entry("all", "全部"));

    private EnumNormalizer() {
    }

    public static String productType(String raw) {
        if (raw == null || raw.isBlank()) {
            return "全部";
        }
        String mapped = TYPE.get(raw.trim().toLowerCase(Locale.ROOT));
        return mapped == null ? raw.trim() : mapped;
    }

    public static String focus(String raw) {
        if (raw == null || raw.isBlank()) {
            return "全部";
        }
        String mapped = FOCUS.get(raw.trim().toLowerCase(Locale.ROOT));
        return mapped == null ? raw.trim() : mapped;
    }
}
