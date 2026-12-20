package com.mobileagent.app.orchestration.node.condition;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Condition classifier — classifies condition string into {@link ConditionType}.
 *
 * <p><b>Core principle: classification examines the condition string ONLY, never stepResults.</b>
 * This prevents semantic conditions from being hijacked by numbers that happen to exist in results.
 *
 * <h3>Classification Rules (priority order)</h3>
 * <ol>
 *   <li>COMPOUND — contains conjunctions (且/并且/或/或者) that separate evaluable sub-conditions</li>
 *   <li>NUMERIC — has comparison operator + numeric threshold + field name</li>
 *   <li>SEMANTIC — everything else (natural language, status checks, ambiguous)</li>
 * </ol>
 *
 * <h3>Why no STATUS type</h3>
 * <p>"如果到账了" / "如果成功" are classified as SEMANTIC — the LLM template already handles
 * status judgment internally. Adding a separate STATUS type adds a classification boundary
 * that doesn't change the evaluation path (both go to LLM) but increases false-classification risk.
 *
 * <h3>PlannerAgent condition format</h3>
 * <p>The planner prompt instructs: {@code condition字段（如"收入>10000"）} and
 * {@code condition="账户可用余额>=1000"}. So PlannerAgent tends to output
 * "字段名+比较符+阈值" for numeric conditions and natural language for semantic conditions.
 * This makes classification reliable.
 */
public class ConditionClassifier {

    /** Conjunctions that indicate COMPOUND condition — must separate two evaluable parts */
    private static final String AND_SPLIT_REGEX = "(?:且|并且|兼|而且|同时|并且还)";
    private static final String OR_SPLIT_REGEX = "(?:或者?|还是)";
    private static final Pattern AND_CONJUNCTION = Pattern.compile(AND_SPLIT_REGEX + "(?=[^\\s]|\\s+[^\\s])");
    private static final Pattern OR_CONJUNCTION = Pattern.compile(OR_SPLIT_REGEX + "(?=[^\\s]|\\s+[^\\s])");

    /** Chinese prefix patterns — stripped before numeric check */
    private static final Pattern PREFIX_PATTERN = Pattern.compile("^(如果|若|假如|要是|倘若)");

    /** Numeric condition pattern: field + operator + number (with optional unit) */
    private static final Pattern NUMERIC_PATTERN = Pattern.compile(
        // Field: one or more non-operator chars
        "[^><=≥≤\\d]+?" +
        // Operator: >=, <=, ==, >, <, or Chinese equivalents
        "(?:>=|<=|==|>|<|大于等于|不小于|≥|小于等于|不超过|不大于|≤|大于|超过|高于|多于|小于|低于|少于|不足|等于|相等|一样)" +
        // Threshold: number with optional unit
        "\\s*[\\d,]+\\.?\\d*\\s*(?:万元|万|元|%)?"
    );

    private ConditionClassifier() {} // utility class

    /**
     * Classify a condition string into its evaluation type.
     *
     * @param condition the condition string from PlannerAgent (e.g., "收入>10000", "如果发了工资")
     * @return the classified ConditionType
     */
    public static ConditionType classify(String condition) {
        if (condition == null || condition.isEmpty()) return ConditionType.SEMANTIC;

        String trimmed = condition.trim();

        // 1. Check COMPOUND first — conjunction separates sub-conditions
        if (isCompound(trimmed)) return ConditionType.COMPOUND;

        // 2. Check NUMERIC — has comparison operator + numeric threshold + field name
        if (isNumeric(trimmed)) return ConditionType.NUMERIC;

        // 3. Everything else is SEMANTIC
        return ConditionType.SEMANTIC;
    }

    /**
     * Detect COMPOUND condition — contains conjunction separating evaluable sub-conditions.
     *
     * <p>Heuristic: only classify as COMPOUND if we can split into two parts
     * where each part independently looks evaluable (not just a noun containing "和").
     *
     * <p>"余额>50000且发了工资" → COMPOUND ✅ (two evaluable parts)
     * <p>"总和" → NOT compound ✅ ("和" is part of noun, second part is empty)
     * <p>"如果发了工资或者到账了" → COMPOUND ✅ (two semantic sub-conditions)
     */
    static boolean isCompound(String condition) {
        // Check AND conjunctions
        if (AND_CONJUNCTION.matcher(condition).find()) {
            // Verify we can split into at least two non-empty parts
            String[] parts = condition.split(AND_SPLIT_REGEX, 2);
            if (parts.length == 2 && !parts[0].trim().isEmpty() && !parts[1].trim().isEmpty()) {
                return true;
            }
        }

        // Check OR conjunctions
        if (OR_CONJUNCTION.matcher(condition).find()) {
            String[] parts = condition.split(OR_SPLIT_REGEX, 2);
            if (parts.length == 2 && !parts[0].trim().isEmpty() && !parts[1].trim().isEmpty()) {
                return true;
            }
        }

        // "和" is ambiguous — only treat as conjunction if it separates two evaluable parts
        // Heuristic: "和" surrounded by spaces, or followed by a field/operator pattern
        // If ambiguous, DON'T classify as COMPOUND — let LLM handle it as SEMANTIC
        if (condition.contains("和")) {
            String[] parts = condition.split("和", 2);
            if (parts.length == 2) {
                String left = parts[0].trim();
                String right = parts[1].trim();
                // Both parts should be at least 2 chars (field name + something)
                // and at least one should look evaluable (contains operator or status keyword)
                if (left.length() >= 2 && right.length() >= 2
                        && (looksEvaluable(left) || looksEvaluable(right))) {
                    return true;
                }
            }
        }

        return false;
    }

    /**
     * Detect NUMERIC condition — has comparison operator + numeric threshold + field name.
     *
     * <p>After stripping Chinese prefixes (如果/若/假如), checks if the condition
     * matches the pattern: field + operator + number.
     *
     * <p>"余额>50000" → NUMERIC ✅
     * <p>"如果余额>=5万" → NUMERIC ✅ (after stripping "如果")
     * <p>"余额够的话" → NOT NUMERIC ✅ (no operator + number)
     * <p>"如果发了工资" → NOT NUMERIC ✅ (no operator + number)
     */
    static boolean isNumeric(String condition) {
        String stripped = PREFIX_PATTERN.matcher(condition).replaceAll("").trim();
        return NUMERIC_PATTERN.matcher(stripped).find();
    }

    /**
     * Quick check if a string looks like an evaluable sub-condition.
     * Used for "和" ambiguity heuristic — doesn't need to be perfect,
     * just conservative enough to avoid false COMPOUND classification.
     */
    private static boolean looksEvaluable(String part) {
        // Contains a comparison operator or keyword
        return part.matches(".*[><=≥≤].*")
            || part.contains("大于") || part.contains("小于") || part.contains("等于")
            || part.contains("超过") || part.contains("不足") || part.contains("高于") || part.contains("低于")
            || part.contains("成功") || part.contains("失败") || part.contains("到账") || part.contains("完成")
            || part.contains("发了") || part.contains("发放") || part.contains("发工资") || part.contains("够");
    }

    /**
     * Split a COMPOUND condition into sub-conditions and detect conjunction type.
     *
     * @return CompoundParts record with sub-conditions and isAnd flag
     */
    public static CompoundParts splitCompound(String condition) {
        // Try AND conjunctions first
        String[] andParts = condition.split(AND_SPLIT_REGEX, 2);
        if (andParts.length == 2 && !andParts[0].trim().isEmpty() && !andParts[1].trim().isEmpty()) {
            return new CompoundParts(
                List.of(andParts[0].trim(), andParts[1].trim()),
                true  // isAnd
            );
        }

        // Try OR conjunctions
        String[] orParts = condition.split(OR_SPLIT_REGEX, 2);
        if (orParts.length == 2 && !orParts[0].trim().isEmpty() && !orParts[1].trim().isEmpty()) {
            return new CompoundParts(
                List.of(orParts[0].trim(), orParts[1].trim()),
                false  // isOr
            );
        }

        // "和" fallback
        String[] heParts = condition.split("和", 2);
        if (heParts.length == 2 && !heParts[0].trim().isEmpty() && !heParts[1].trim().isEmpty()) {
            return new CompoundParts(
                List.of(heParts[0].trim(), heParts[1].trim()),
                true  // "和" defaults to AND
            );
        }

        // Shouldn't reach here if isCompound() returned true, but defensive
        return new CompoundParts(List.of(condition), true);
    }

    /**
     * Parsed compound condition parts.
     *
     * @param subConditions list of sub-condition strings
     * @param isAnd true=AND logic, false=OR logic
     */
    public record CompoundParts(List<String> subConditions, boolean isAnd) {}
}
