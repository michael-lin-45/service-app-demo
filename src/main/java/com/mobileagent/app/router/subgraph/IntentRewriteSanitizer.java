package com.mobileagent.app.router.subgraph;

/** L1 rewrite must never surface ContextRouter/internal routing reasons as user text. */
final class IntentRewriteSanitizer {

    private IntentRewriteSanitizer() {
    }

    static String usableRewritten(String rewritten, String userInput) {
        if (isInternalReasoning(rewritten)) {
            return userInput;
        }
        return rewritten;
    }

    static boolean isInternalReasoning(String text) {
        if (text == null || text.isBlank()) {
            return true;
        }
        return text.contains("无活跃意图")
                || text.contains("必定为新意图")
                || text.contains("当前无活跃意图")
                || text.contains("LLM调用失败")
                || text.contains("解析失败");
    }
}
