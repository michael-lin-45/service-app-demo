package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.StepStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Condition check node — evaluates step conditions and determines next routing.
 * Routing logic:
 * 1. Check for reroute signal (intent change) → "replan"
 * 2. Evaluate current step condition (e.g. "余额>50000") → code-first + LLM fallback
 * 3. Mark current step COMPLETED/SKIPPED/FAILED based on condition
 * 4. Determine next step → "nextStep" / "complete"
 *
 * The actual routing is done by routeAfterCondition() in GraphConfig,
 * which reads the REROUTE_SIGNAL and ORCH_STATUS from state.
 */
@Slf4j
@Component
public class OrchestrationCondition {

    /**
     * Check conditions and determine next route.
     * Returns state updates + routing signal (via REROUTE_SIGNAL).
     *
     * @return Map of state updates. The actual routing is done by routeAfterCondition() in GraphConfig.
     */
    public Map<String, Object> checkAndRoute(OverAllState state) {
        Map<String, Object> updates = new LinkedHashMap<>();

        // 0. 检查 L2 子图 interrupt — 如果有等待问题，暂停编排（不标记步骤完成）
        String waitingQuestion = (String) state.value(OrchestrationStateKeys.WAITING_QUESTION).orElse("");
        String interruptionReason = (String) state.value(OrchestrationStateKeys.INTERRUPTION_REASON).orElse("");
        if (waitingQuestion != null && !waitingQuestion.isEmpty()) {
            log.info("[OrchestrationCondition] L2 interrupt detected: question={}, reason={}", waitingQuestion, interruptionReason);
            updates.put(OrchestrationStateKeys.ORCH_STATUS, "WAITING_USER");
            // 不标记当前步骤为 COMPLETED — 它还没执行完
            // 不前进 currentStepIndex — 恢复后重新执行同一步骤
            // 不清除 WAITING_QUESTION — extractFinalResult 需要它来检测中断
            return updates;
        }

        // 1. Check reroute signal
        String reroute = (String) state.value(OrchestrationStateKeys.REROUTE_SIGNAL).orElse("");
        if (reroute != null && !reroute.isEmpty()) {
            log.info("[OrchestrationCondition.checkAndRoute] Reroute signal detected: {}", reroute);
            // Don't clear reroute signal here — let routeAfterCondition read it
            return updates;
        }

        int currentIdx = (int) state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
        @SuppressWarnings("unchecked")
        List<?> stepsRaw = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());

        // 2. Collect step results from state for condition evaluation
        Map<String, Object> stepResults = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        Map<String, Object> rawResults = (Map<String, Object>) state.value(OrchestrationStateKeys.STEP_RESULTS).orElse(Map.of());
        if (rawResults != null) stepResults.putAll(rawResults);

        // Also collect agent outputKey results (bill_result, transfer_result, etc.)
        // These are written by ReactAgent outputKey mechanism
        for (String key : state.data().keySet()) {
            if (key.endsWith("_result") && !stepResults.containsKey(key)) {
                Object val = state.value(key).orElse(null);
                if (val != null) {
                    stepResults.put(key, val);
                    // Extract text from AssistantMessage if needed
                    if (val instanceof org.springframework.ai.chat.messages.Message msg) {
                        stepResults.put(key + "_text", msg.getText());
                    }
                }
            }
        }

        log.info("[OrchestrationCondition] stepResults available: keys={}", stepResults.keySet());

        // 3. Mark current step as COMPLETED (it finished executing since we're in conditionCheckNode)
        OrchestrationStep currentStep = getStep(stepsRaw, currentIdx);
        if (currentStep != null && currentStep.getStatus() == StepStatus.RUNNING) {
            currentStep.setStatus(StepStatus.COMPLETED);
            log.info("[OrchestrationCondition.checkAndRoute] Step {} marked COMPLETED", currentIdx);
        }

        // 4. Find next PENDING step (with real stepResults for condition evaluation)
        int nextIdx = findNextPendingStep(stepsRaw, currentIdx + 1, stepResults);

        // 4. Update state
        updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, nextIdx);
        updates.put(OrchestrationStateKeys.STEP_STATUS, StepStatus.COMPLETED.name());

        if (nextIdx >= 0) {
            OrchestrationStep nextStep = getStep(stepsRaw, nextIdx);
            String nextAction = nextStep != null ? describeStep(nextStep) : "";
            updates.put(OrchestrationStateKeys.NEXT_ACTION, nextAction);
            updates.put(OrchestrationStateKeys.ORCH_STATUS, "EXECUTING");
            log.info("[OrchestrationCondition.checkAndRoute] Next step: index={} domain={}", nextIdx,
                nextStep != null ? nextStep.getDomain() : "none");
        } else {
            updates.put(OrchestrationStateKeys.NEXT_ACTION, "无（全部完成）");
            updates.put(OrchestrationStateKeys.ORCH_STATUS, "DONE");
            log.info("[OrchestrationCondition.checkAndRoute] All steps completed");
        }

        return updates;
    }

    /**
     * Evaluate a step's condition string (e.g. "余额>50000")
     * Code-first approach: try pattern matching first, LLM fallback later.
     *
     * @param condition   The condition string from OrchestrationStep
     * @param stepResults Results from previous steps, used for condition evaluation
     * @return true if condition is met or no condition exists
     */
    public boolean evaluateCondition(String condition, Map<String, Object> stepResults) {
        if (condition == null || condition.isEmpty()) return true; // No condition = always execute

        // Phase 1: Simple pattern matching for common conditions
        // Pattern: "X>Y" or "X>=Y" or "X<Y" where X is a result key and Y is a number
        try {
            String trimmed = condition.trim();

            // Greater than: "X>Y" or "X≥Y"
            if (trimmed.contains(">") || trimmed.contains("≥")) {
                String[] parts = trimmed.split("[>≥]");
                if (parts.length == 2) {
                    double threshold = Double.parseDouble(parts[1].trim().replaceAll("[^0-9.]", ""));
                    return compareStepResults(stepResults, threshold, (val, thresh) -> val > thresh);
                }
            }

            // Less than: "X<Y" or "X≤Y"
            if (trimmed.contains("<") || trimmed.contains("≤")) {
                String[] parts = trimmed.split("[<≤]");
                if (parts.length == 2) {
                    double threshold = Double.parseDouble(parts[1].trim().replaceAll("[^0-9.]", ""));
                    return compareStepResults(stepResults, threshold, (val, thresh) -> val < thresh);
                }
            }

            // Equal: "X==Y" or "X=Y"
            if (trimmed.contains("==") || trimmed.matches(".*[^<>!=]=[^=].*")) {
                String[] parts = trimmed.split("==?");
                if (parts.length == 2) {
                    double threshold = Double.parseDouble(parts[1].trim().replaceAll("[^0-9.]", ""));
                    return compareStepResults(stepResults, threshold, (val, thresh) ->
                        Math.abs(val - thresh) < 0.01);
                }
            }
        } catch (Exception e) {
            log.warn("[OrchestrationCondition.evaluateCondition] Pattern matching failed for condition: {}", condition, e);
        }

        // Phase 1 fallback: default to true (LLM evaluation is Phase 2)
        log.info("[OrchestrationCondition.evaluateCondition] Condition '{}' could not be code-evaluated, defaulting to true", condition);
        return true;
    }

    @FunctionalInterface
    private interface ThresholdComparator {
        boolean compare(double value, double threshold);
    }

    private boolean compareStepResults(Map<String, Object> stepResults, double threshold, ThresholdComparator comparator) {
        boolean anyNumberFound = false;

        for (Object val : stepResults.values()) {
            String text = null;

            if (val instanceof Number) {
                double d = ((Number) val).doubleValue();
                anyNumberFound = true;
                if (comparator.compare(d, threshold)) return true;
                continue;
            }

            if (val instanceof String) {
                text = (String) val;
            } else if (val instanceof org.springframework.ai.chat.messages.Message msg) {
                text = msg.getText();
            }

            if (text != null) {
                // Remove comma thousands separators: "12,800" → "12800"
                String normalized = text.replaceAll("(\\d),(\\d)", "$1$2");
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("[\\d]+\\.?[\\d]*").matcher(normalized);
                while (m.find()) {
                    try {
                        double d = Double.parseDouble(m.group());
                        anyNumberFound = true;
                        if (comparator.compare(d, threshold)) return true;
                    } catch (NumberFormatException ignored) {}
                }
            }
        }

        // If no numbers found at all, can't evaluate condition → default to true (execute step)
        if (!anyNumberFound) {
            log.info("[OrchestrationCondition.compareStepResults] No numbers found in step results, defaulting to true");
            return true;
        }

        return false;
    }

    private int findNextPendingStep(List<?> steps, int startIdx, Map<String, Object> stepResults) {
        for (int i = startIdx; i < steps.size(); i++) {
            OrchestrationStep step = getStep(steps, i);
            if (step != null && (step.getStatus() == StepStatus.PENDING || step.getStatus() == null)) {
                // Check condition with real step results
                if (evaluateCondition(step.getCondition(), stepResults)) {
                    return i;
                } else {
                    step.setStatus(StepStatus.SKIPPED);
                    log.info("[OrchestrationCondition.findNextPendingStep] Step {} SKIPPED (condition not met: {})",
                        i, step.getCondition());
                }
            }
        }
        return -1; // No more pending steps
    }

    @SuppressWarnings("unchecked")
    private OrchestrationStep getStep(List<?> steps, int index) {
        if (steps == null || index < 0 || index >= steps.size()) return null;
        Object obj = steps.get(index);
        return obj instanceof OrchestrationStep ? (OrchestrationStep) obj : null;
    }

    private String describeStep(OrchestrationStep step) {
        return step != null ? step.getIntent() + "→" + step.getDescription() : "";
    }
}
