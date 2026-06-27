package com.mobileagent.app.orchestration;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Relevance detection — determines if user input is a response to a waiting
 * question vs a new intent vs a cancellation vs a conditional answer.
 *
 * <h3>Phase 2B: Two-phase classification</h3>
 * <ul>
 *   <li>Phase 1: Fast keyword rules (0 latency) — ANSWER / CANCEL / MAY_CONTAIN_CONDITION</li>
 *   <li>Phase 2: LLM classification (~200ms) — precise ABCD classification</li>
 * </ul>
 *
 * <h3>Classification Result Types</h3>
 * <ul>
 *   <li>ANSWER — user is answering the waiting question</li>
 *   <li>NEW_INTENT — user has a new intent (no conditional answer)</li>
 *   <li>NEW_INTENT_WITH_CONDITION — user has new intent + conditional answer for current question</li>
 *   <li>CANCEL — user wants to cancel</li>
 * </ul>
 */
@Slf4j
@Component
public class OrchestrationRelevance {

    private final ChatClient relevanceChatClient;

    private static final Set<String> CANCEL_KEYWORDS = Set.of(
        "取消", "算了", "不要了", "放弃", "不了", "不转了", "别转了"
    );

    private static final Set<String> CANCEL_ALL_KEYWORDS = Set.of(
        "全部取消", "都不要了", "全都取消", "全部算了", "都算了"
    );

    private static final Set<String> CONFIRM_WORDS = Set.of(
        "确认", "是", "对", "好", "同意", "继续", "没错", "嗯", "是的"
    );

    /** Conditional keywords for Phase 1 fast bypass — loose match, never miss */
    private static final Set<String> CONDITION_KEYWORDS = Set.of(
        "如果", "要是", "假如", "倘若", "若", "的话", "万一", "假设", "的话就"
    );

    public OrchestrationRelevance(@Qualifier("domainChatClient") ChatClient relevanceChatClient) {
        this.relevanceChatClient = relevanceChatClient;
    }

    // ==================== Classification Result ====================

    public enum InputClassification {
        ANSWER,                  // User is answering the waiting question
        NEW_INTENT,              // User has a new intent (pure, no conditional)
        NEW_INTENT_WITH_CONDITION, // User has new intent + conditional answer
        CANCEL,                  // User wants to cancel current step
        CANCEL_ALL               // User wants to cancel all steps
    }

    @Data
    public static class ClassificationResult {
        private InputClassification type;
        private String newIntent;       // For NEW_INTENT and NEW_INTENT_WITH_CONDITION
        private String condition;       // For NEW_INTENT_WITH_CONDITION (structured, e.g. "收入>10000")
        private String answerIfMet;     // For NEW_INTENT_WITH_CONDITION
        private boolean cancelIfNotMet; // For NEW_INTENT_WITH_CONDITION — cancel interrupted step if condition not met

        public static ClassificationResult answer() {
            ClassificationResult r = new ClassificationResult();
            r.setType(InputClassification.ANSWER);
            return r;
        }

        public static ClassificationResult newIntent(String intent) {
            ClassificationResult r = new ClassificationResult();
            r.setType(InputClassification.NEW_INTENT);
            r.setNewIntent(intent);
            return r;
        }

        public static ClassificationResult newIntentWithCondition(String intent, String condition, String answerIfMet, boolean cancelIfNotMet) {
            ClassificationResult r = new ClassificationResult();
            r.setType(InputClassification.NEW_INTENT_WITH_CONDITION);
            r.setNewIntent(intent);
            r.setCondition(condition);
            r.setAnswerIfMet(answerIfMet);
            r.setCancelIfNotMet(cancelIfNotMet);
            return r;
        }

        public static ClassificationResult cancel() {
            ClassificationResult r = new ClassificationResult();
            r.setType(InputClassification.CANCEL);
            return r;
        }

        public static ClassificationResult cancelAll() {
            ClassificationResult r = new ClassificationResult();
            r.setType(InputClassification.CANCEL_ALL);
            return r;
        }
    }

    // ==================== Main Classification API ====================

    /**
     * Classify user input relative to the waiting question.
     * Two-phase: Phase 1 keyword rules (0ms) → Phase 2 LLM (~200ms).
     */
    public ClassificationResult classifyInput(String userInput, String waitingQuestion) {
        if (userInput == null || userInput.isBlank()) {
            return ClassificationResult.answer();
        }
        String trimmed = userInput.trim();

        // === Phase 1: Fast keyword rules (0 latency) ===

        // 1. Cancel all check (before single cancel)
        if (isCancelAllIntent(trimmed)) {
            log.info("[OrchestrationRelevance.classifyInput] CANCEL_ALL detected: '{}'", trimmed);
            return ClassificationResult.cancelAll();
        }

        // 2. Cancel check
        if (isCancellationIntent(trimmed)) {
            log.info("[OrchestrationRelevance.classifyInput] CANCEL detected: '{}'", trimmed);
            return ClassificationResult.cancel();
        }

        // 3. Pure number/short answer → likely ANSWER
        if (isLikelyAnswer(trimmed, waitingQuestion)) {
            log.info("[OrchestrationRelevance.classifyInput] ANSWER (quick bypass): '{}'", trimmed);
            return ClassificationResult.answer();
        }

        // 4. May contain condition → skip to Phase 2 for precise extraction
        boolean mayContainCondition = mayContainCondition(trimmed);

        // 5. If no condition keywords and input is short/simple → Phase 2 for NEW_INTENT vs ANSWER
        // If condition keywords present → Phase 2 for NEW_INTENT_WITH_CONDITION extraction

        // === Phase 2: LLM classification (~200ms) ===
        try {
            ClassificationResult result = classifyWithLLM(trimmed, waitingQuestion);
            log.info("[OrchestrationRelevance.classifyInput] LLM result: type={}, newIntent='{}', condition='{}'",
                result.getType(), result.getNewIntent(), result.getCondition());
            return result;
        } catch (Exception e) {
            log.warn("[OrchestrationRelevance.classifyInput] LLM classification failed, defaulting to ANSWER: {}", e.getMessage());
            return ClassificationResult.answer();
        }
    }

    // ==================== Legacy API (backward compatibility) ====================

    /**
     * Is the user input a cancellation intent?
     */
    public boolean isCancellationIntent(String userInput) {
        if (userInput == null || userInput.isBlank()) return false;
        String trimmed = userInput.trim();
        return CANCEL_KEYWORDS.stream()
            .anyMatch(kw -> trimmed.equals(kw) ||
                (trimmed.startsWith(kw) && trimmed.length() > kw.length() &&
                    isPunctuation(trimmed.charAt(kw.length()))));
    }

    /**
     * Is the user input a cancel-all intent?
     */
    public boolean isCancelAllIntent(String userInput) {
        if (userInput == null || userInput.isBlank()) return false;
        String trimmed = userInput.trim();
        return CANCEL_ALL_KEYWORDS.stream()
            .anyMatch(kw -> trimmed.contains(kw));
    }

    /**
     * Is the user input relevant to the waiting question?
     * Legacy API — kept for backward compatibility.
     */
    public boolean isRelevant(String userInput, String waitingQuestion) {
        if (waitingQuestion == null || waitingQuestion.isEmpty()) return true;
        if (userInput == null || userInput.isBlank()) return false;
        ClassificationResult result = classifyInput(userInput, waitingQuestion);
        return result.getType() == InputClassification.ANSWER;
    }

    // ==================== Phase 1: Fast Rules ====================

    private boolean isLikelyAnswer(String input, String waitingQuestion) {
        // Confirmation words → relevant to any waiting question
        if (CONFIRM_WORDS.contains(input)) return true;

        // Pure numbers → likely answering an amount question
        if (input.matches("^\\d+(\\.\\d+)?$")) return true;

        // Number with unit (e.g. "5000元", "300股") → likely an answer
        if (input.matches("^\\d+(\\.\\d+)?[元块万股份]?$")) return true;

        // NOTE: removed "short input + question waiting = answer" rule —
        // "先看看收入" is 5 chars but is NOT an answer to "转多少金额".
        // Let Phase 2 LLM decide for non-trivial inputs.

        return false;
    }

    /**
     * Fast check: does the input possibly contain a conditional clause?
     * Loose matching —宁可误中不可漏判. Precise extraction is done by Phase 2 LLM.
     */
    private boolean mayContainCondition(String input) {
        if (input == null || input.length() < 6) return false;
        return CONDITION_KEYWORDS.stream().anyMatch(input::contains);
    }

    // ==================== Phase 2: LLM Classification ====================

    private ClassificationResult classifyWithLLM(String userInput, String waitingQuestion) {
        String prompt = """
            当前系统正在等待用户回答：'%s'
            用户输入：'%s'

            请判断用户的意图：
            A) 回答当前问题（用户主要在回答当前问题，即使同时包含了对后续步骤的补充说明或额外请求）
               判断标准：用户输入中包含对当前问题的直接回答（如金额、数量、名称等）
               例：问题='转多少钱'，输入='转1000，然后再买1000股' → A（转1000是回答，再买1000股是补充）
               例：问题='买多少股'，输入='1000股，顺便转500给我妈' → A（1000股是回答，转500是补充）
               例：问题='转多少钱'，输入='500' → A
            B) 提出了新的意图（用户没有回答当前问题，而是提出了一个全新的、与当前问题无关的请求）
               判断标准：用户输入中不包含对当前问题的回答，完全偏离了当前话题
               例：问题='转多少钱'，输入='先查查余额' → B
               例：问题='转多少钱'，输入='帮我解读一下朝朝盈' → B
            C) 提出了新意图，同时附带对当前问题的条件性回答
               例：'先查收入，如果超过1万就转5000' → 新意图='查收入'，条件='收入>10000'，满足时答案='5000'，不满足时取消=false
               例：'看看余额，要是余额够就转5000' → 新意图='查余额'，条件='余额够'，满足时答案='5000'，不满足时取消=false
               例：'查一下月收入，假如超一万的话转5000过去' → 新意图='查月收入'，条件='收入>10000'，满足时答案='5000'，不满足时取消=false
               例：'先查收入，如果大于10万就继续，否则就算了' → 新意图='查收入'，条件='收入>100000'，满足时答案='继续'，不满足时取消=true
               例：'看看余额，要是够就转，不够就不转了' → 新意图='查余额'，条件='余额够'，满足时答案='转'，不满足时取消=true
            D) 想取消当前操作

            关键区分：A和B的区别在于用户是否回答了当前问题。如果用户输入中包含对当前问题的直接回答（即使还有其他内容），应判为A。
            只有当用户完全不回答当前问题、转向新话题时，才判为B。

            如果是B或C，提取新意图内容（自然语言描述即可，后续由规划器确定具体域和意图）。
            如果是C，额外提取条件和条件满足时的答案。
            条件请用结构化格式（如'收入>10000'），方便后续程序评估。
            cancelIfNotMet表示条件不满足时用户是否明确表示要取消/放弃当前操作（如"否则就算了"、"不够就不转了"）。

            仅回复JSON，不要其他文字：
            {"type":"A","newIntent":"","condition":"","answerIfMet":"","cancelIfNotMet":false}
            """.formatted(
            waitingQuestion != null ? waitingQuestion : "",
            userInput
        );

        String response = relevanceChatClient.prompt()
            .user(prompt)
            .call()
            .content();

        return parseClassificationResponse(response, userInput);
    }

    private ClassificationResult parseClassificationResponse(String response, String originalInput) {
        if (response == null || response.isBlank()) {
            return ClassificationResult.answer();
        }

        try {
            // Strip markdown fences if present
            String json = response.trim();
            if (json.startsWith("```")) {
                int firstNewline = json.indexOf('\n');
                int lastBacktick = json.lastIndexOf("```");
                if (firstNewline > 0 && lastBacktick > firstNewline) {
                    json = json.substring(firstNewline + 1, lastBacktick).trim();
                }
            }

            // Find JSON object
            int start = json.indexOf('{');
            int end = json.lastIndexOf('}');
            if (start < 0 || end < 0) {
                log.warn("[OrchestrationRelevance] No JSON found in LLM response: {}", response);
                return ClassificationResult.answer();
            }
            json = json.substring(start, end + 1);

            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var node = mapper.readTree(json);

            String type = node.path("type").asText("A");
            String newIntent = node.path("newIntent").asText("");
            String condition = node.path("condition").asText("");
            String answerIfMet = node.path("answerIfMet").asText("");
            boolean cancelIfNotMet = node.path("cancelIfNotMet").asBoolean(false);

            return switch (type) {
                case "B" -> ClassificationResult.newIntent(newIntent.isEmpty() ? originalInput : newIntent);
                case "C" -> ClassificationResult.newIntentWithCondition(
                    newIntent.isEmpty() ? originalInput : newIntent,
                    condition,
                    answerIfMet,
                    cancelIfNotMet);
                case "D" -> ClassificationResult.cancel();
                default -> ClassificationResult.answer(); // A or unknown
            };
        } catch (Exception e) {
            log.warn("[OrchestrationRelevance] Failed to parse LLM response: {}", e.getMessage());
            return ClassificationResult.answer();
        }
    }

    private boolean isPunctuation(char c) {
        return c == ' ' || c == '，' || c == ',' || c == '。' || c == '.' || c == '！' || c == '?';
    }
}
