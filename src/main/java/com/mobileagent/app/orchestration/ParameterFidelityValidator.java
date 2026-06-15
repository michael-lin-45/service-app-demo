package com.mobileagent.app.orchestration;

import com.mobileagent.app.orchestration.model.OrchestrationStep;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Validates that amounts in rewrittenInput match the original request.
 * Prevents LLM hallucination from altering monetary values during step rewriting.
 *
 * Handles Chinese number formats: 万 (10k), 元, 块
 */
@Slf4j
@Component
public class ParameterFidelityValidator {

    private static final Pattern AMOUNT_PATTERN = Pattern.compile("(\\d+\\.?\\d*)[万元块]?");
    private static final Pattern AMOUNT_WITH_UNIT = Pattern.compile("(\\d+\\.?\\d*)万");

    /**
     * Validate that monetary amounts in rewrittenInput match the original request.
     * Returns true if amounts are consistent or no amounts to validate.
     *
     * @param originalRequest The user's original input (e.g. "转3000给妈妈")
     * @param step            The orchestration step with rewrittenInput
     * @return true if amounts are consistent
     */
    public boolean validate(String originalRequest, OrchestrationStep step) {
        if (originalRequest == null || step == null || step.getRewrittenInput() == null) {
            return true; // Nothing to validate
        }

        Set<BigDecimal> originalAmounts = extractAmounts(originalRequest);
        Set<BigDecimal> rewrittenAmounts = extractAmounts(step.getRewrittenInput());

        if (originalAmounts.isEmpty() || rewrittenAmounts.isEmpty()) {
            return true; // No amounts to compare
        }

        // Check: every amount in original should appear in rewritten (or be close)
        for (BigDecimal original : originalAmounts) {
            boolean found = rewrittenAmounts.stream()
                .anyMatch(r -> r.compareTo(original) == 0 || isCloseEnough(r, original));
            if (!found) {
                log.warn("[ParameterFidelityValidator.validate] Amount mismatch: original={} not found in rewritten amounts={}",
                    original, rewrittenAmounts);
                return false;
            }
        }

        return true;
    }

    /**
     * Extract monetary amounts from text, handling Chinese units.
     * Priority: "万" unit amounts first (multiplied by 10000), then regular amounts.
     *
     * @param text Input text containing amounts
     * @return Set of extracted amounts as BigDecimal
     */
    Set<BigDecimal> extractAmounts(String text) {
        Set<BigDecimal> amounts = new LinkedHashSet<>();
        if (text == null) return amounts;

        // Track positions already consumed by 万-unit amounts to avoid double-counting
        Set<Integer> consumedPositions = new HashSet<>();

        // First try 万 unit (e.g. "3万" → 30000)
        Matcher wanMatcher = AMOUNT_WITH_UNIT.matcher(text);
        while (wanMatcher.find()) {
            try {
                BigDecimal amount = new BigDecimal(wanMatcher.group(1)).multiply(new BigDecimal("10000"));
                amounts.add(amount);
                consumedPositions.add(wanMatcher.start(1));
            } catch (NumberFormatException ignored) {}
        }

        // Then try regular amounts (e.g. "3000元" → 3000)
        Matcher matcher = AMOUNT_PATTERN.matcher(text);
        while (matcher.find()) {
            // Skip if this position was already consumed by a 万-unit match
            if (consumedPositions.contains(matcher.start(1))) continue;
            try {
                BigDecimal amount = new BigDecimal(matcher.group(1));
                if (amount.compareTo(BigDecimal.TEN) >= 0) { // Ignore small numbers (likely not amounts)
                    amounts.add(amount);
                }
            } catch (NumberFormatException ignored) {}
        }

        return amounts;
    }

    private boolean isCloseEnough(BigDecimal a, BigDecimal b) {
        return a.subtract(b).abs().compareTo(new BigDecimal("0.01")) <= 0;
    }
}
