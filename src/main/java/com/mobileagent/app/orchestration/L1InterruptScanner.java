package com.mobileagent.app.orchestration;

import com.mobileagent.app.domain.DomainHandler;
import com.mobileagent.app.domain.L1ContextSnapshot;
import com.mobileagent.app.router.registry.DomainServiceRegistry;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Scans all domain handlers for L1 interrupt contexts.
 *
 * <p>Traverses DomainServiceRegistry to collect ActiveContexts from all handlers,
 * building a structured summary for PlannerAgent awareness. Also detects cancel
 * signals in user input to identify L1 intents that should be adopted-then-cancelled.
 */
@Slf4j
@Component
public class L1InterruptScanner {

    private final DomainServiceRegistry domainServiceRegistry;

    public L1InterruptScanner(DomainServiceRegistry domainServiceRegistry) {
        this.domainServiceRegistry = domainServiceRegistry;
    }

    /**
     * Scan all domain handlers for L1 interrupts.
     *
     * <p>If cancel signal detected in userInput, all L1 interrupts are marked as
     * cancelled (deferred release — StepPreparator handles actual resource cleanup).
     * Otherwise, interrupts are summarized for PlannerAgent adoption.
     *
     * @param sessionId session ID
     * @param userInput user input for cancel signal detection (null = skip detection)
     * @return scan result with summary string and cancelled intents list
     */
    public L1InterruptScanResult scan(String sessionId, String userInput) {
        boolean hasCancelSignal = detectCancelSignal(userInput);

        List<L1ContextSnapshot.ActiveContext> allInterrupts = new ArrayList<>();
        List<L1ContextSnapshot.ActiveContext> cancelledInterrupts = new ArrayList<>();

        for (DomainHandler handler : domainServiceRegistry.getAllHandlers()) {
            try {
                L1ContextSnapshot snapshot = handler.collectL1Context(sessionId);
                if (snapshot != null && !snapshot.isEmpty() && snapshot.activeContexts() != null) {
                    if (hasCancelSignal) {
                        cancelledInterrupts.addAll(snapshot.activeContexts());
                    } else {
                        allInterrupts.addAll(snapshot.activeContexts());
                    }
                }
            } catch (Exception e) {
                log.debug("[L1InterruptScanner.scan] handler={} collectL1Context failed: {}",
                    handler.getDomainName(), e.getMessage());
            }
        }

        if (!cancelledInterrupts.isEmpty()) {
            List<CancelledL1Intent> cancelledData = cancelledInterrupts.stream()
                .map(ac -> new CancelledL1Intent(ac.intent(), ac.domain(), ac.threadId()))
                .toList();

            StringBuilder summary = new StringBuilder();
            summary.append("【L1中断上下文 — 以下意图已被用户明确取消，请纳入计划，系统会自动取消这些步骤】");
            for (L1ContextSnapshot.ActiveContext ac : cancelledInterrupts) {
                summary.append("\n- 意图: ").append(ac.intent())
                       .append(", 域: ").append(ac.domain())
                       .append(" (用户取消，需领养后取消)");
            }
            summary.append("\n注意：被取消意图的 rewrittenInput 写'用户取消该操作'即可，系统会在步骤执行前自动标记为CANCELLED并释放L1资源。");

            log.info("[L1InterruptScanner.scan] Adopting {} cancelled L1 interrupts (deferred release)",
                cancelledInterrupts.size());
            return new L1InterruptScanResult(summary.toString(), cancelledData);
        }

        if (allInterrupts.isEmpty()) {
            return new L1InterruptScanResult(null, null);
        }

        StringBuilder summary = new StringBuilder();
        summary.append("【L1中断上下文 — 以下意图已有L1子图中断，请结合用户话术按顺序编排，该领养的意图需纳入计划】");
        for (L1ContextSnapshot.ActiveContext ac : allInterrupts) {
            summary.append("\n- 意图: ").append(ac.intent());
            summary.append(", 域: ").append(ac.domain());
            if (ac.lastQuestion() != null && !ac.lastQuestion().isEmpty()) {
                summary.append(", 中断提问: \"").append(ac.lastQuestion()).append("\"");
            }
            if (ac.userMessages() != null && !ac.userMessages().isEmpty()) {
                summary.append(", 用户已输入: ");
                for (String msg : ac.userMessages()) {
                    summary.append("\"").append(msg).append("\" ");
                }
            }
        }
        summary.append("\n注意：被领养意图的 rewrittenInput 只需写用户本次输入中与该意图相关的内容，" +
            "中断提问和用户历史交互会在步骤执行前由系统自动合并补全。");

        log.info("[L1InterruptScanner.scan] Found {} L1 interrupts across all domains", allInterrupts.size());
        return new L1InterruptScanResult(summary.toString(), null);
    }

    /**
     * Detect cancel signals in user input.
     * Cancel words: 算了/取消/不要了/不X了/不想了/不用了/放弃
     */
    private boolean detectCancelSignal(String userInput) {
        if (userInput == null || userInput.isEmpty()) return false;
        String[] cancelWords = {"算了", "取消", "不要了", "不想了", "不用了", "放弃"};
        for (String word : cancelWords) {
            if (userInput.contains(word)) {
                log.info("[L1InterruptScanner.detectCancelSignal] Detected cancel signal '{}' in input", word);
                return true;
            }
        }
        if (userInput.matches(".*不.{1,3}了.*")) {
            log.info("[L1InterruptScanner.detectCancelSignal] Detected cancel pattern '不X了' in input");
            return true;
        }
        return false;
    }

    // ==================== Inner classes ====================

    @Data
    public static class CancelledL1Intent {
        private final String intent;
        private final String domain;
        private final String threadId;
    }

    @Data
    public static class L1InterruptScanResult {
        private final String summary;
        private final List<CancelledL1Intent> cancelledL1Intents;

        public L1InterruptScanResult(String summary, List<CancelledL1Intent> cancelledL1Intents) {
            this.summary = summary;
            this.cancelledL1Intents = cancelledL1Intents != null ? cancelledL1Intents : List.of();
        }
    }
}
