package com.mobileagent.app.i18n;

import com.mobileagent.app.util.TemplateUtils;
import java.util.Set;

/** Fixed resource identities; input text and observability UI never select a prompt. */
public final class PromptTemplateResolver {
    private PromptTemplateResolver() {}
    private static final Set<String> IDS = Set.of("l0-domain-rules", "l1-context-rules",
            "l1-context-simple-rules", "l1-intention-rules", "orch-planner", "orch-summary",
            "orch-condition-eval", "orch-answer-split", "chat-dialog", "chat-service",
            "domain-transfer", "domain-bill", "domain-wealth", "extract-transfer", "extract-bill",
            "extract-filter", "extract-interpret", "extract-purchase", "extract-risk", "extract-compare");

    public static String resolve(String id, String locale) {
        if (!IDS.contains(id)) throw new IllegalArgumentException("Unregistered prompt identity");
        return TemplateUtils.loadTemplate("prompts/" + id + (AppLocale.isEnglish(locale) ? ".en.st" : ".st"));
    }

    /** 已登记的提示词身份清单（门禁与清单核对用，不可由输入文本动态扩展）。 */
    public static Set<String> ids() {
        return IDS;
    }

    public static String current(String originalPath) {
        if (!AppLocale.isEnglish(TurnContext.locale())) return TemplateUtils.loadTemplate(originalPath);
        if (originalPath == null || !originalPath.startsWith("prompts/") || !originalPath.endsWith(".st"))
            throw new IllegalArgumentException("Unregistered prompt resource");
        return resolve(originalPath.substring(8, originalPath.length() - 3), TurnContext.locale());
    }
}
