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

    /** 能识别但数据源无法提供的字段（unavailable-fields） → intentName */
    private final Map<String, String> unavailableFieldToIntent = new LinkedHashMap<>();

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
            if (intentName == null) {
                continue;
            }
            if (intent.getUnavailableFields() != null) {
                for (String field : intent.getUnavailableFields()) {
                    if (field == null || field.isEmpty()) continue;
                    unavailableFieldToIntent.putIfAbsent(field, intentName);
                }
            }
            if (intent.getProvidesFields() == null) {
                continue;
            }
            for (String field : intent.getProvidesFields()) {
                if (field == null || field.isEmpty()) continue;
                // First intent wins for a given field pattern (deterministic ordering)
                fieldToIntent.putIfAbsent(field, intentName);
            }
        }

        log.info("[ConditionFieldProviderResolver] Built field→intent mapping ({} entries): {}; unavailable-fields ({} entries): {}",
            fieldToIntent.size(), fieldToIntent, unavailableFieldToIntent.size(), unavailableFieldToIntent);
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


    /** Account numeric conditions use exact declared synonyms and the available-amount projection. */
    Optional<List<String>> resolveAccountAmountLabels(String fieldName) {
        return resolveProviderIntent(fieldName)
                .filter("BILL_ACCOUNT_QUERY"::equals)
                .map(intent -> {
                    boolean declared = fieldToIntent.entrySet().stream().anyMatch(
                            entry -> intent.equals(entry.getValue()) && fieldName.equalsIgnoreCase(entry.getKey()));
                    if (!declared) {
                        return List.of();
                    }
                    // A request may use the common term "account balance". The P10 display can
                    // also use it for the distinct total, so that output label is excluded here.
                    return fieldToIntent.entrySet().stream()
                            .filter(entry -> intent.equals(entry.getValue()))
                            .map(Map.Entry::getKey)
                            .filter(label -> !label.equalsIgnoreCase("account balance") && !label.equals("账户余额"))
                            .filter(label -> !isDeclaredUnavailable(label))
                            .toList();
                });
    }

    /**
     * Resolve alias field names from the same provider intent.
     *
     * <p>When a condition field name (e.g., "剩余金额") doesn't directly appear in
     * L2 step results, but a sibling field from the same provider intent (e.g., "可用余额")
     * does, this method returns those sibling fields as aliases for fallback extraction.
     *
     * <p><b>收紧后的语义（1108）：</b>别名只允许是**同义字段**，即同一意图 {@code provides-fields}
     * 中声明的字段——它们属于同一账户、同一币种范围。{@code unavailable-fields}（如总资产、持仓）
     * 不参与别名：字段被声明为不可提供时直接返回空列表，调用方按不可评估处理，禁止用可用余额顶替。
     *
     * <p>Example: fieldName="剩余金额" → provider=BILL_ACCOUNT_QUERY →
     * aliases=["余额", "可用余额"] (仅提供字段中的同义项)
     *
     * @param fieldName the field name extracted from a condition
     * @return list of alias field names from the same provider intent (may be empty)
     */
    public List<String> resolveAliasFields(String fieldName) {
        if (fieldName == null || fieldName.isEmpty()) {
            return List.of();
        }
        if (isDeclaredUnavailable(fieldName)) {
            log.info("[ConditionFieldProviderResolver] Field '{}' is declared unavailable — no aliases", fieldName);
            return List.of();
        }

        // 1. Find provider intent for this field
        Optional<String> providerOpt = resolveProviderIntent(fieldName);
        if (providerOpt.isEmpty()) {
            return List.of();
        }
        String providerIntent = providerOpt.get();

        // 2. Collect all provides-fields from that intent, excluding the original fieldName
        //    且排除被声明为不可提供的字段（双保险，防止配置把同一字段同时写进两边）
        List<String> aliases = new ArrayList<>();
        for (Map.Entry<String, String> entry : fieldToIntent.entrySet()) {
            if (providerIntent.equals(entry.getValue())
                    && !fieldName.equals(entry.getKey())
                    && !unavailableFieldToIntent.containsKey(entry.getKey())) {
                aliases.add(entry.getKey());
            }
        }

        log.debug("[ConditionFieldProviderResolver] Alias fields for '{}': provider={}, aliases={}",
            fieldName, providerIntent, aliases);
        return aliases;
    }

    /**
     * 字段是否被某个意图显式声明为「可识别、但当前数据源无法提供」（{@code unavailable-fields}）。
     *
     * <p>命中时条件必须判为 NOT_EVALUABLE：既不能拿 {@code provides-fields} 的同义别名
     * （如可用余额）顶替，也不能交给 LLM 猜测。</p>
     *
     * @param fieldName 条件里出现的字段名（如 "总资产"、"持仓"、"账户总资产"）
     * @return true 表示该字段被显式声明为不可提供
     */
    public boolean isDeclaredUnavailable(String fieldName) {
        if (fieldName == null || fieldName.isEmpty()) {
            return false;
        }
        String lowerField = fieldName.toLowerCase();
        for (String pattern : unavailableFieldToIntent.keySet()) {
            if (pattern != null && !pattern.isEmpty() && lowerField.contains(pattern.toLowerCase())) {
                return true;
            }
        }
        return false;
    }
}
