package com.mobileagent.app.orchestration.node.condition;

import com.mobileagent.app.data.SubGraphProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Resolves which intent provides a given condition field by inverting
 * the {@code provides-fields} mapping declared in {@code routing.intents}.
 *
 * <h3>Core Principle</h3>
 * <p>Configuration is the single source of truth. The field→intent mapping is
 * derived at construction time by iterating {@link SubGraphProperties#getIntents()}
 * and inverting each intent's {@code providesFields} list. No field names are
 * hardcoded in Java.
 *
 * <h3>Matching Semantics</h3>
 * <p>Uses case-insensitive {@code contains} match — same semantics as
 * {@link FieldTargetedExtractor}. For example, if {@code provides-fields} contains
 * "余额", then a condition field "账户可用余额" will match because it contains "余额".
 *
 * <h3>Usage</h3>
 * <p>When a condition references a field (e.g., "收入>10000" → field "收入") that
 * is not provided by any existing step in the plan, this resolver finds the
 * provider intent (e.g., BILL_QUERY) so the orchestrator can auto-insert a
 * prerequisite query step.
 */
@Slf4j
@Component
public class ConditionFieldProviderResolver {

    /** fieldPattern → intentName (deterministic ordering via LinkedHashMap) */
    private final Map<String, String> fieldToIntent = new LinkedHashMap<>();

    /**
     * Build the inverted field→intent map from {@code routing.intents} configuration.
     *
     * @param subGraphProperties the routing properties (auto-injected by Spring)
     */
    public ConditionFieldProviderResolver(SubGraphProperties subGraphProperties) {
        if (subGraphProperties == null || subGraphProperties.getIntents() == null) {
            log.warn("[ConditionFieldProviderResolver] SubGraphProperties or intents is null — field→intent map will be empty");
            return;
        }

        for (SubGraphProperties.SubGraphConfigProps intent : subGraphProperties.getIntents()) {
            String intentName = intent.getName();
            if (intentName == null || intent.getProvidesFields() == null) {
                continue;
            }
            for (String field : intent.getProvidesFields()) {
                if (field == null || field.isEmpty()) continue;
                // First intent wins for a given field pattern (deterministic ordering)
                fieldToIntent.putIfAbsent(field, intentName);
            }
        }

        log.info("[ConditionFieldProviderResolver] Built field→intent mapping ({} entries): {}",
            fieldToIntent.size(), fieldToIntent);
    }

    /**
     * Resolve the provider intent for a given field name.
     *
     * <p>Iterates all configured field patterns and returns the first intent whose
     * pattern is contained in {@code fieldName} (case-insensitive). This mirrors
     * the {@code contains} semantics used by {@link FieldTargetedExtractor} so that
     * a configured pattern like "余额" matches a condition field like "账户可用余额".
     *
     * @param fieldName the field name extracted from a condition (e.g., "收入", "账户可用余额")
     * @return the provider intent name, or empty if no configured pattern matches
     */
    private Optional<String> resolveProviderIntent(String fieldName) {
        if (fieldName == null || fieldName.isEmpty()) {
            return Optional.empty();
        }
        String lowerField = fieldName.toLowerCase();
        for (Map.Entry<String, String> entry : fieldToIntent.entrySet()) {
            String pattern = entry.getKey();
            if (pattern != null && !pattern.isEmpty()
                    && lowerField.contains(pattern.toLowerCase())) {
                return Optional.of(entry.getValue());
            }
        }
        return Optional.empty();
    }

    /**
     * Resolve alias field names from the same provider intent.
     *
     * <p>When a condition field name (e.g., "剩余金额") doesn't directly appear in
     * L2 step results, but a sibling field from the same provider intent (e.g., "可用余额")
     * does, this method returns those sibling fields as aliases for fallback extraction.
     *
     * <p>How it works:
     * <ol>
     *   <li>Find the provider intent for the given fieldName</li>
     *   <li>Collect ALL provides-fields from that intent, EXCLUDING the original fieldName</li>
     *   <li>Return as a list — caller tries each alias until one matches</li>
     * </ol>
     *
     * <p>Example: fieldName="剩余金额" → provider=BILL_ACCOUNT_QUERY →
     * aliases=["余额", "可用余额", "总资产", "持仓"] (all other provides-fields from BILL_ACCOUNT_QUERY)
     *
     * @param fieldName the field name extracted from a condition
     * @return list of alias field names from the same provider intent (may be empty)
     */
    public List<String> resolveAliasFields(String fieldName) {
        if (fieldName == null || fieldName.isEmpty()) {
            return List.of();
        }

        // 1. Find provider intent for this field
        Optional<String> providerOpt = resolveProviderIntent(fieldName);
        if (providerOpt.isEmpty()) {
            return List.of();
        }
        String providerIntent = providerOpt.get();

        // 2. Collect all provides-fields from that intent, excluding the original fieldName
        List<String> aliases = new ArrayList<>();
        for (Map.Entry<String, String> entry : fieldToIntent.entrySet()) {
            if (providerIntent.equals(entry.getValue()) && !fieldName.equals(entry.getKey())) {
                aliases.add(entry.getKey());
            }
        }

        log.debug("[ConditionFieldProviderResolver] Alias fields for '{}': provider={}, aliases={}",
            fieldName, providerIntent, aliases);
        return aliases;
    }
}
