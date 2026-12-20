package com.mobileagent.app.i18n;

/**
 * 模型调用角色。机器路由与操作类确认不追加“用英文回答”块。
 */
public enum PromptRole {
    MACHINE,
    USER_VISIBLE,
    OPERATION;

    public static PromptRole ofAgentName(String agentName) {
        if (agentName == null || agentName.isBlank()) {
            return MACHINE;
        }
        String name = agentName.trim().toLowerCase(java.util.Locale.ROOT);
        if (containsAny(name,
                "router", "extract", "planner", "plannode", "classifier", "intent")) {
            return MACHINE;
        }
        if (containsAny(name,
                "purchase", "transfer", "confirm", "payment", "askamount", "askfund",
                "askdebit", "askrisk", "submit", "auth")) {
            return OPERATION;
        }
        return USER_VISIBLE;
    }

    private static boolean containsAny(String name, String... tokens) {
        for (String token : tokens) {
            if (name.contains(token)) {
                return true;
            }
        }
        return false;
    }
}
