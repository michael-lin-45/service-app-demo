package com.mobileagent.app.orchestration.node.condition;

import org.springframework.ai.chat.messages.Message;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Field-targeted value extractor — replaces the old scan-all-numbers approach.
 *
 * <h3>Core Principle</h3>
 * <p>Extracts the numeric value associated with a SPECIFIC field name from step results,
 * instead of scanning all values for ANY number. This eliminates false positives from
 * serial numbers, dates, and values from unrelated fields.
 *
 * <h3>How it works</h3>
 * <pre>
 * Condition: "收入>10000"  →  fieldName = "收入"
 * Step result: "余额15086.50，收入8000元"
 *
 * Old approach (compareStepResults):
 *   regex matches 15086.50 → 15086.50 > 10000 → TRUE ❌ (wrong field!)
 *
 * New approach (FieldTargetedExtractor):
 *   regex matches "收入" followed by number → 8000 → 8000 > 10000 → FALSE ✅
 * </pre>
 *
 * <h3>Field matching rules</h3>
 * <ul>
 *   <li>Uses {@code contains} semantics — "收入" matches "工资收入", "本月收入", "账户收入"</li>
 *   <li>After field name, skips non-digit chars (：:，,空格约) then captures the number</li>
 *   <li>First match wins — if the field appears multiple times, takes the value after the first occurrence</li>
 *   <li>If field not found in any result → returns null (caller falls back to LLM)</li>
 * </ul>
 *
 * <h3>Why this eliminates all 4 current bugs</h3>
 * <ol>
 *   <li>Serial number: "TXN123456789" won't match field "余额" → no false positive</li>
 *   <li>Multi-number: "余额15086.50，收入8000" with field "收入" → matches 8000, not 15086.50</li>
 *   <li>Semantic hijack: impossible — semantic conditions never reach this extractor</li>
 *   <li>Dates: "20240115" won't match field "收入" → no false positive</li>
 * </ol>
 */
public class FieldTargetedExtractor {

    /**
     * Pattern: fieldName (or text containing it) followed by optional separators then a number.
     *
     * <p>Examples this matches:
     * <ul>
     *   <li>"收入8000" → captures 8000</li>
     *   <li>"收入：8000元" → captures 8000</li>
     *   <li>"工资收入约8000.50" → captures 8000.50</li>
     *   <li>"本月收入：12,345.67元" → captures 12,345.67</li>
     * </ul>
     *
     * <p>Examples this does NOT match:
     * <ul>
     *   <li>"余额15086.50" when field="收入" → no "收入" before 15086.50</li>
     *   <li>"TXN123456789" when field="余额" → no "余额" before the number</li>
     * </ul>
     */
    private static final String VALUE_PATTERN_TEMPLATE = "%s[^\\d]*?([\\d,]+\\.?\\d*)";


    private static final String STRICT_LABEL_VALUE_TEMPLATE =
            "(?m)(?:^|[，；;])\\h*(?:[-*]\\h+)?(?:\\*\\*)?(?:%s)(?:\\*\\*)?\\h*[:：=]\\h*([^\\r\\n，；;]*)";
    private static final Pattern AVAILABLE_AMOUNT = Pattern.compile(
            "(?:(?:CNY|RMB)\\h+)?([+-]?(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d+)?)(?:\\h*(?:元|CNY|RMB))?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPLAY_CURRENCY = Pattern.compile(
            "(?mi)(?:^|[，；;])\\h*(?:[-*]\\h+)?(?:\\*\\*)?(?:币种|Currency)(?:\\*\\*)?\\h*[:：=]\\h*([^\\r\\n，；;]*)");

    /**
     * Account amount labels must contain one valid scalar. Repeated values may agree,
     * but a malformed value or any disagreement makes the result unavailable.
     */
    static Double extractConsistentAccountAmount(List<String> labels, Map<String, Object> results) {
        if (labels.isEmpty()) {
            return null;
        }
        String alternatives = labels.stream().map(Pattern::quote).collect(Collectors.joining("|"));
        Pattern labelPattern = Pattern.compile(
                String.format(STRICT_LABEL_VALUE_TEMPLATE, alternatives), Pattern.CASE_INSENSITIVE);
        BigDecimal value = null;
        for (Object result : results.values()) {
            String text = extractTextValue(result);
            if (text == null) {
                continue;
            }
            Matcher currency = DISPLAY_CURRENCY.matcher(text);
            while (currency.find()) {
                String code = currency.group(1).strip();
                if (!"CNY".equalsIgnoreCase(code) && !"RMB".equalsIgnoreCase(code)) {
                    return null;
                }
            }
            Matcher label = labelPattern.matcher(text);
            while (label.find()) {
                Matcher amount = AVAILABLE_AMOUNT.matcher(label.group(1).strip());
                if (!amount.matches()) {
                    return null;
                }
                BigDecimal next = new BigDecimal(amount.group(1).replace(",", ""));
                if (value != null && value.compareTo(next) != 0) {
                    return null;
                }
                value = next;
            }
        }
        return value != null && Double.isFinite(value.doubleValue()) ? value.doubleValue() : null;
    }

    private FieldTargetedExtractor() {} // utility class

    /**
     * Extract the numeric value associated with fieldName from step results.
     *
     * @param fieldName the field name extracted from the condition (e.g., "收入", "余额", "账户可用余额")
     * @param stepResults scoped step results (already filtered to depended-on step by caller)
     * @return the extracted numeric value, or null if field not found in results
     */
    public static Double extract(String fieldName, Map<String, Object> stepResults) {
        if (fieldName == null || fieldName.isEmpty() || stepResults == null || stepResults.isEmpty()) {
            return null;
        }

        Pattern fieldPattern = Pattern.compile(
            String.format(VALUE_PATTERN_TEMPLATE, Pattern.quote(fieldName)),
            Pattern.CASE_INSENSITIVE
        );

        for (Map.Entry<String, Object> entry : stepResults.entrySet()) {
            String text = extractTextValue(entry.getValue());
            if (text == null || text.isEmpty()) continue;

            Matcher m = fieldPattern.matcher(text);
            if (m.find()) {
                String numberStr = m.group(1).replaceAll(",", "");
                try {
                    double value = Double.parseDouble(numberStr);
                    return value;
                } catch (NumberFormatException e) {
                    // Unlikely but defensive — continue to next result
                    continue;
                }
            }
        }

        // Field name not found in any result value
        return null;
    }

    /**
     * Extract text value from various result types (String, Message, Number, etc.)
     * Public — used by OrchestrationCondition.evaluateWithLLM().
     */
    public static String extractTextValue(Object value) {
        if (value == null) return null;
        if (value instanceof Number num) return num.toString();
        if (value instanceof String s) return s;
        if (value instanceof Message msg) return msg.getText();
        return value.toString();
    }
}
