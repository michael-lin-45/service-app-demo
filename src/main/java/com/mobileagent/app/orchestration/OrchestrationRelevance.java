package com.mobileagent.app.orchestration;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Relevance detection — determines if user input is a response to a waiting
 * question vs a new intent.
 *
 * Phase 1: Keyword-based heuristic (current implementation).
 * Phase 2: LLM-based relevance check (future enhancement).
 */
@Slf4j
@Component
public class OrchestrationRelevance {

    private final ChatClient relevanceChatClient;

    private static final Set<String> CANCEL_KEYWORDS = Set.of(
        "取消", "算了", "不要了", "放弃", "不了", "不转了", "别转了"
    );

    private static final Set<String> CONFIRM_WORDS = Set.of(
        "确认", "是", "对", "好", "同意", "继续", "没错", "嗯", "是的"
    );

    public OrchestrationRelevance(@Qualifier("domainChatClient") ChatClient relevanceChatClient) {
        this.relevanceChatClient = relevanceChatClient;
    }

    /**
     * Is the user input a cancellation intent?
     *
     * @param userInput The user's latest input
     * @return true if the input matches a cancellation keyword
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
     * Is the user input relevant to the waiting question?
     * If not relevant → user has a new intent → should start new orchestration instead of resuming.
     *
     * Phase 1: Keyword-based relevance check.
     * Phase 2: LLM-based relevance check (to be added).
     *
     * @param userInput       The user's latest input
     * @param waitingQuestion The question the system is waiting for an answer to
     * @return true if the input appears relevant to the waiting question
     */
    public boolean isRelevant(String userInput, String waitingQuestion) {
        if (waitingQuestion == null || waitingQuestion.isEmpty()) return true;
        if (userInput == null || userInput.isBlank()) return false;

        String trimmed = userInput.trim();

        // Cancellation is always "relevant" in the sense that it addresses the current flow
        if (isCancellationIntent(trimmed)) return true;

        // Confirmation words → relevant to any waiting question
        if (CONFIRM_WORDS.contains(trimmed)) return true;

        // If user input contains numbers (likely answering an amount question), relevant
        if (trimmed.matches(".*\\d+.*")) return true;

        // If user input is short and the question asks for specific info, likely relevant
        if (trimmed.length() <= 20 && waitingQuestion.contains("？")) return true;

        // Phase 1: default to relevant (avoid incorrectly starting new orchestration)
        log.info("[OrchestrationRelevance.isRelevant] Input='{}' vs question='{}' → relevant (Phase 1 default)",
            userInput, waitingQuestion);
        return true;
    }

    private boolean isPunctuation(char c) {
        return c == ' ' || c == '，' || c == ',' || c == '。' || c == '.' || c == '！' || c == '?';
    }
}
