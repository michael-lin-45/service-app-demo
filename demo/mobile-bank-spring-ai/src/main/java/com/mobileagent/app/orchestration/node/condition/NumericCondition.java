package com.mobileagent.app.orchestration.node.condition;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parsed numeric condition — field name + comparison operator + threshold.
 *
 * <p>Represents a condition like "收入>10000" or "余额>=5万", parsed into structured form:
 * <ul>
 *   <li>fieldName: "收入" / "余额" — used for field-targeted extraction from step results</li>
 *   <li>operator: ">" / ">=" / "<=" / "<" / "==" — comparison operator</li>
 *   <li>threshold: 10000 / 50000 — numeric value after unit conversion (万→×10000)</li>
 * </ul>
 *
 * <p>Parsing flow:
 * <ol>
 *   <li>Strip prefix: "如果" / "若" / "假如"</li>
 *   <li>Normalize Chinese operators: "大于等于"→">=", "大于"→">", etc.</li>
 *   <li>Split on operator → fieldName + thresholdStr</li>
 *   <li>Parse threshold with unit conversion: "5万"→50000, "5万元"→50000</li>
 * </ol>
 *
 * <p>Only parses the simplest single-comparison form.
 * Complex conditions (AND/OR, multiple operators) fall through to SEMANTIC → LLM.
 */
public record NumericCondition(String fieldName, String operator, double threshold) {

    /** Ordered operators — check >= before >, <= before <, == last */
    private static final List<String[]> OPERATOR_PATTERNS = List.of(
        new String[]{">=", ">=", "大于等于|不小于|≥"},
        new String[]{"<=", "<=", "小于等于|不超过|不大于|≤"},
        new String[]{"==", "==", "等于|相等|一样"},
        new String[]{">", ">", "大于|超过|高于|多于"},
        new String[]{"<", "<", "小于|低于|少于|不足"}
    );

    /** Chinese prefix patterns to strip before parsing */
    private static final String PREFIX_PATTERN = "^(如果|若|假如|要是|倘若)";
    private static final Pattern COMPARISON_OPERATOR = Pattern.compile(">=|<=|==|>|<");

    /** Unit conversion patterns */
    private static final Pattern UNIT_PATTERN = Pattern.compile("([\\d,]+\\.?\\d*)\\s*(万元|万|元|%|个点)?");
    private static final Pattern CNY_THRESHOLD = Pattern.compile(
            "(?:(?:CNY|RMB)\\h+)?([+-]?(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d+)?)(?:\\h*(万元|万|元|CNY|RMB))?",
            Pattern.CASE_INSENSITIVE);

    /**
     * Compare a step result value against this condition's threshold.
     */
    public boolean compare(double value) {
        return switch (operator) {
            case ">=" -> value >= threshold;
            case "<=" -> value <= threshold;
            case ">"  -> value > threshold;
            case "<"  -> value < threshold;
            case "==" -> Math.abs(value - threshold) < 0.01;
            default   -> false;
        };
    }

    /**
     * Parse a condition string into a NumericCondition.
     *
     * <p>Only handles the simplest single-comparison form: "field op threshold".
     * Returns null if:
     * <ul>
     *   <li>No comparison operator found</li>
     *   <li>Operator found but no numeric threshold after it</li>
     *   <li>No field name before the operator</li>
     *   <li>Contains AND/OR connectors (且/并且/或/或者) — these are COMPOUND, not NUMERIC</li>
     * </ul>
     *
     * @param condition raw condition string from PlannerAgent (e.g., "收入>10000", "如果余额>=5万")
     * @return parsed NumericCondition, or null if not a simple numeric condition
     */
    public static NumericCondition parse(String condition) {
        return parse(condition, false);
    }

    static NumericCondition parseCny(String condition) {
        return parse(condition, true);
    }

    static String comparisonField(String condition) {
        String normalized = normalizeComparison(condition.trim());
        Matcher operator = COMPARISON_OPERATOR.matcher(normalized);
        return operator.find() ? normalized.substring(0, operator.start()).strip() : "";
    }

    private static NumericCondition parse(String condition, boolean cnyOnly) {
        if (condition == null || condition.isEmpty()) return null;

        String normalized = condition.trim();

        // Reject compound conditions — they should be classified as COMPOUND, not NUMERIC
        if (normalized.contains("且") || normalized.contains("并且") || normalized.contains("或者")
                || normalized.contains("或") || normalized.contains(" AND ") || normalized.contains(" OR ")) {
            // "或" check: only if not part of a word like "或许"
            // Simple heuristic: if "或" is followed by "者" or surrounded by spaces, it's a conjunction
            // For safety, any "或" in the condition triggers compound classification
            return null;
        }

        normalized = normalizeComparison(normalized);

        // Try each operator in priority order (>= before >, <= before <)
        for (String[] opDef : OPERATOR_PATTERNS) {
            String symbolicOp = opDef[1];
            int idx = normalized.indexOf(symbolicOp);
            if (idx <= 0) continue;  // No match or operator at the start (no field name)

            String fieldPart = normalized.substring(0, idx).trim();
            String thresholdPart = normalized.substring(idx + symbolicOp.length()).trim();

            // Field name must be non-empty (e.g., "收入", "余额", "账户可用余额")
            if (fieldPart.isEmpty()) continue;

            // Parse threshold with unit conversion
            Double threshold = cnyOnly ? parseCnyThreshold(thresholdPart) : parseThreshold(thresholdPart);
            if (threshold == null) continue;

            return new NumericCondition(fieldPart, symbolicOp, threshold);
        }

        return null;
    }

    private static String normalizeComparison(String condition) {
        String normalized = condition.replaceAll(PREFIX_PATTERN, "").trim();
        for (String[] opDef : OPERATOR_PATTERNS) {
            normalized = normalized.replaceAll(opDef[2], opDef[1]);
        }
        return normalized;
    }

    /**
     * Parse threshold string with unit conversion.
     *
     * <p>Supports: "50000", "5万", "5万元", "50000元", "5%"
     *
     * @return parsed threshold value, or null if not a valid number
     */
    static Double parseThreshold(String str) {
        if (str == null || str.isEmpty()) return null;
        str = str.trim();

        Matcher m = UNIT_PATTERN.matcher(str);
        if (!m.find()) return null;

        try {
            String numStr = m.group(1).replaceAll(",", "");
            double value = Double.parseDouble(numStr);

            String unit = m.group(2);
            if ("万".equals(unit) || "万元".equals(unit)) {
                value *= 10000;
            }
            // "元" — no conversion needed
            // "%" — keep as-is (percentage comparison handled at caller level)

            return value;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double parseCnyThreshold(String text) {
        Matcher matcher = CNY_THRESHOLD.matcher(text);
        if (!matcher.matches()) {
            return null;
        }
        double value = Double.parseDouble(matcher.group(1).replace(",", ""));
        if ("万".equals(matcher.group(2)) || "万元".equals(matcher.group(2))) {
            value *= 10_000;
        }
        return Double.isFinite(value) ? value : null;
    }

    @Override
    public String toString() {
        return fieldName + operator + threshold;
    }
}
