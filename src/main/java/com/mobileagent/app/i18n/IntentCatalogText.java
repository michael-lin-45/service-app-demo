package com.mobileagent.app.i18n;

import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.data.SubGraphProperties.SubGraphConfigProps;

import java.util.List;
import java.util.Map;
import java.util.MissingResourceException;
import java.util.ResourceBundle;

/**
 * English text for the intent/domain catalog injected into English prompts (F17).
 *
 * <p>Only descriptive text is translated. Canonical intent names, domain names, intent
 * types, param-schema keys, prerequisites and skill names stay verbatim. A missing English
 * entry falls back to the source (Chinese) text instead of inventing one.
 */
public final class IntentCatalogText {

    static final String ENGLISH_BUNDLE = "i18n.intent-catalog_en";

    private IntentCatalogText() {
    }

    public static String description(String intentName, String source) {
        return englishOrSource("intent." + intentName + ".description", source);
    }

    public static String scope(String intentName, String source) {
        return englishOrSource("intent." + intentName + ".scope", source);
    }

    public static String domainDescription(String domainName, String source) {
        return englishOrSource("domain." + domainName + ".description", source);
    }

    public static String groupDisplayName(String groupId, String source) {
        return englishOrSource("group." + groupId + ".name", source);
    }

    private static String englishOrSource(String key, String source) {
        String value;
        try {
            value = ResourceBundle.getBundle(ENGLISH_BUNDLE).getString(key);
        } catch (MissingResourceException e) {
            return source;
        }
        return value;
    }

    /**
     * {@code - 域: X, 意图: Y, 类型: Z, 说明: D, [适用场景: S], [前置: P]} for Chinese turns;
     * the same machine identifiers with English labels and localized text for English turns.
     */
    public static String plannerIntentList(List<SubGraphConfigProps> intents, boolean english) {
        return plannerIntentList(intents, english, true);
    }

    public static String plannerIntentList(List<SubGraphConfigProps> intents, boolean english,
                                           boolean includePrerequisites) {
        StringBuilder list = new StringBuilder();
        for (SubGraphConfigProps intent : intents) {
            String type = intent.getIntentType() != null ? intent.getIntentType() : "UNKNOWN";
            if (english) {
                list.append("- domain: ").append(intent.getDomain())
                        .append(", intent: ").append(intent.getName())
                        .append(", type: ").append(type)
                        .append(", description: ").append(description(intent.getName(), intent.getDescription()));
                if (intent.getScope() != null && !intent.getScope().isEmpty()) {
                    list.append(", scope: ").append(scope(intent.getName(), intent.getScope()));
                }
                if (includePrerequisites) {
                    appendPrerequisites(list, intent, ", prerequisites: ");
                }
                list.append("\n");
                continue;
            }
            list.append("- 域: ").append(intent.getDomain())
                    .append(", 意图: ").append(intent.getName())
                    .append(", 类型: ").append(type)
                    .append(", 说明: ").append(intent.getDescription());
            if (intent.getScope() != null && !intent.getScope().isEmpty()) {
                list.append(", 适用场景: ").append(intent.getScope());
            }
            if (includePrerequisites) {
                appendPrerequisites(list, intent, ", 前置: ");
            }
            list.append("\n");
        }
        return list.toString();
    }

    /** {@code - DOMAIN: description} lines for the orchestration planner; empty descriptions are skipped. */
    public static String domainDescriptionList(Map<String, SubGraphProperties.DomainProps> domains, boolean english) {
        StringBuilder list = new StringBuilder();
        for (Map.Entry<String, SubGraphProperties.DomainProps> entry : domains.entrySet()) {
            String description = entry.getValue() != null ? entry.getValue().getDescription() : null;
            if (description == null || description.isEmpty()) {
                continue;
            }
            if (english) {
                description = domainDescription(entry.getKey(), description);
            }
            list.append("- ").append(entry.getKey()).append(": ").append(description).append("\n");
        }
        return list.toString();
    }

    private static void appendPrerequisites(StringBuilder list, SubGraphConfigProps intent, String label) {
        if ("SKILL".equals(intent.getIntentType()) && intent.getPrerequisites() != null
                && !intent.getPrerequisites().isEmpty()) {
            list.append(label).append(String.join(", ", intent.getPrerequisites()));
        }
    }
}
