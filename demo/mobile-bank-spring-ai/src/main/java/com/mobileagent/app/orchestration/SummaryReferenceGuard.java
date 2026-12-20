package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.i18n.Messages;
import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.orchestration.model.*;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Presentation-only reference consistency; not a validator of arbitrary financial assertions. */
final class SummaryReferenceGuard {
    private SummaryReferenceGuard() {}

    private static final Set<String> READ_ONLY = Set.of("BILL_QUERY", "BILL_ACCOUNT_QUERY", "WEALTH_FILTER",
            "WEALTH_RECOMMEND", "WEALTH_INTERPRET", "WEALTH_RISK_ASSESSMENT", "WEALTH_PORTFOLIO_COMPARE",
            "WEALTH_PLANNING_REPORT", "WEALTH_MARKET_INSIGHT", "ACCOUNT_ASSET_ANALYSIS");

    record Projection(String content, boolean rejected, boolean unavailable) {}

    static Projection project(OverAllState state, String generated) {
        List<?> raw = state.<List<?>>value(OrchestrationStateKeys.STEPS).orElse(List.of());
        // Unknown plan entries cannot be classified as safe read-only operations.
        if (raw.isEmpty() || raw.stream().anyMatch(o -> !(o instanceof OrchestrationStep s)
                || !READ_ONLY.contains(s.getIntent() == null ? "" : s.getIntent()))) {
            return new Projection(generated, false, false);
        }
        Map<?,?> results = state.<Map<?,?>>value(OrchestrationStateKeys.STEP_PUBLIC_RESULTS).orElse(Map.of());
        List<String> recorded = new ArrayList<>();
        int missing = 0;
        for (Object item : raw) {
            OrchestrationStep step = (OrchestrationStep) item;
            if (step.getStatus() != StepStatus.COMPLETED) continue;
            // Dedicated completed-body snapshot; transient metadata cannot prove text provenance.
            Object value = results.get(step.getStepId());
            if (value instanceof String text && !text.isBlank()) recorded.add(text);
            else missing++;
        }
        Set<String> allowed = references(String.join("\n", recorded));
        Set<String> claimed = references(generated == null ? "" : generated);
        // 记录里存在产品 code、但摘要一个都没引用：出口缺口，必须回退到已记录结果。
        boolean missingCitation = !allowed.isEmpty() && claimed.isEmpty();
        boolean ungrounded = !allowed.containsAll(claimed);
        boolean amountMismatch = !amountsGrounded(String.join("\n", recorded), generated == null ? "" : generated);
        if (!missingCitation && !ungrounded && !amountMismatch) return new Projection(generated, false, false);

        String locale = state.<String>value(OrchestrationStateKeys.TURN_LOCALE).orElse("zh-CN");
        if (recorded.isEmpty()) return new Projection(Messages.get("summary.resultsUnavailable", locale), true, true);
        String shown = Messages.get("summary.recordedResults", locale) + "\n\n" + String.join("\n\n", recorded);
        if (missing > 0) shown += "\n\n" + Messages.get("summary.partialResults", locale);
        return new Projection(shown, true, false);
    }

    private static Set<String> references(String text) {
        return com.mobileagent.app.i18n.ProductReferences.references(text);
    }

    /** 带币种标记的金额（CNY/RMB/USD/¥/$/元/块）；百分比收益率不参与金额一致性。 */
    private static final Pattern CURRENCY_AMOUNT = Pattern.compile(
            "(?:CNY|RMB|USD|EUR|¥|￥|\\$)\\s?([0-9][0-9,]*(?:\\.[0-9]+)?)"
                    + "|([0-9][0-9,]*(?:\\.[0-9]+)?)\\s?(万)?\\s?(?:元|块)");

    /**
     * 字段级白名单：只对这些标签后的金额做「存在性 + 值」校验；
     * 其余自然语言数字不逐一比较，避免把投资金额、比例等无关数字误判为冲突。
     */
    private static final Pattern FIELD_AMOUNT = Pattern.compile(
            "(总资产|账户余额|可用余额|持仓市值|持仓金额|冻结金额|可用额度|总市值|应还金额|账单金额)"
                    + "[^0-9\\n]{0,10}"
                    + "((?:CNY|RMB|USD|EUR|¥|￥|\\$)\\s?[0-9][0-9,]*(?:\\.[0-9]+)?"
                    + "|[0-9][0-9,]*(?:\\.[0-9]+)?\\s*(?:万)?\\s*(?:元|块)?)");

    /** 记录值里的金额原样集合。 */
    private static Set<String> recordedAmounts(String recorded) {
        Set<String> values = new HashSet<>();
        var matcher = CURRENCY_AMOUNT.matcher(recorded);
        while (matcher.find()) {
            String raw = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
            values.add(normalizeAmount(raw));
        }
        return values;
    }

    /**
     * 摘要里的金额一致性：
     * 1) 字段级白名单（总资产/可用余额等）必须「存在 + 值正确」，字段与值要配对，防止整体缺失或把余额换成别的金额；
     * 2) 其余带币种金额不逐一比较，只拦把记录值改写成「万」单位约数（328650 → 32.87 万）这类近似改写。
     */
    private static boolean amountsGrounded(String recorded, String generated) {
        Map<String, Set<String>> requiredFields = fieldAmounts(recorded);
        Map<String, Set<String>> generatedFields = fieldAmounts(generated);
        for (Map.Entry<String, Set<String>> entry : requiredFields.entrySet()) {
            Set<String> shown = generatedFields.get(entry.getKey());
            // 集合相等而不是 containsAll：同一字段里「正确值 + 冲突值」并存也必须拦截。
            if (shown == null || !shown.equals(entry.getValue())) return false;
        }
        Set<String> recordedValues = recordedAmounts(recorded);
        if (recordedValues.isEmpty()) return true;
        var matcher = CURRENCY_AMOUNT.matcher(generated == null ? "" : generated);
        while (matcher.find()) {
            String raw = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
            String value = normalizeAmount(raw);
            if (recordedValues.contains(value)) continue;
            boolean wan = matcher.group(3) != null;
            if (wan && approximatesWan(value, recordedValues)) return false;
        }
        return true;
    }

    /** 本轮必须保留的字段（字段标签白名单）→ 记录中的金额值（已统一为绝对数值）。 */
    private static Map<String, Set<String>> fieldAmounts(String text) {
        Map<String, Set<String>> values = new LinkedHashMap<>();
        var matcher = FIELD_AMOUNT.matcher(text == null ? "" : text);
        while (matcher.find()) {
            String raw = matcher.group(2);
            String number = normalizeAmount(raw.replaceAll("[^0-9.]", ""));
            if (raw.contains("万")) {
                try {
                    number = new java.math.BigDecimal(number).multiply(java.math.BigDecimal.valueOf(10000))
                            .stripTrailingZeros().toPlainString();
                } catch (NumberFormatException ignored) {
                    continue;
                }
            }
            values.computeIfAbsent(matcher.group(1), key -> new LinkedHashSet<>()).add(number);
        }
        return values;
    }

    /** 万单位约数是否只是某个记录值的近似改写（相对误差 1%% 内）。 */
    private static boolean approximatesWan(String value, Set<String> recordedValues) {
        try {
            var wan = new java.math.BigDecimal(value).multiply(java.math.BigDecimal.valueOf(10000));
            for (String candidate : recordedValues) {
                var exact = new java.math.BigDecimal(candidate);
                if (exact.signum() == 0) continue;
                var ratio = wan.subtract(exact).abs().divide(exact.abs(), java.math.MathContext.DECIMAL64);
                if (ratio.compareTo(new java.math.BigDecimal("0.01")) <= 0) return true;
            }
        } catch (NumberFormatException ignored) {
            return false;
        }
        return false;
    }

    private static String normalizeAmount(String raw) {
        try {
            return new java.math.BigDecimal(raw.replace(",", "")).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException ignored) {
            return raw.replace(",", "");
        }
    }
}
