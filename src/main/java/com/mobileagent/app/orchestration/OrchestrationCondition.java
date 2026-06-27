package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.orchestration.model.ConditionalAnswer;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.StepStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Condition check node — evaluates step conditions and determines next routing.
 *
 * <h3>Phase 2A Enhancement</h3>
 * <ul>
 *   <li>INTERRUPTED steps have priority over PENDING steps</li>
 *   <li>Dependency check: dependsOnStepIndex must be COMPLETED before step can execute</li>
 *   <li>Conditional answer evaluation (Phase 2D): when a step completes, check if any
 *       INTERRUPTED step has a conditionalAnswer depending on it</li>
 *   <li>AUTO_RESUME signal: when conditional answer condition is met, auto-resume without waiting</li>
 * </ul>
 */
@Slf4j
@Component
public class OrchestrationCondition {

    /**
     * Check conditions and determine next route.
     *
     * <p>Priority order:
     * <ol>
     *   <li>CANCEL / CANCEL_ALL → cancel steps, continue or DONE</li>
     *   <li>WAITING_QUESTION non-empty → mark step INTERRUPTED, WAITING_USER</li>
     *   <li>REROUTE_SIGNAL → replan</li>
     *   <li>Mark current step COMPLETED</li>
     *   <li>Check conditional answers (Phase 2D) — if condition met → AUTO_RESUME</li>
     *   <li>Find INTERRUPTED step (lowest level first) → resume it (NEW_INTENT return)</li>
     *   <li>Find next PENDING step (with dependency check) → execute</li>
     *   <li>Nothing found → DONE</li>
     * </ol>
     */
    public Map<String, Object> checkAndRoute(OverAllState state) {
        Map<String, Object> updates = new LinkedHashMap<>();

        // Clear one-shot signals from previous cycle — prevents stale routing.
        // AUTO_RESUME signals are set by THIS node when a conditional answer's condition is met,
        // consumed by routeAfterCondition (next edge), and must be cleared on the NEXT call
        // to this node so they don't persist and cause wrong routing.
        updates.put(OrchestrationStateKeys.AUTO_RESUME_STEP_ID, "");
        updates.put(OrchestrationStateKeys.AUTO_RESUME_ANSWER, "");

        // Read common state early (needed for CANCEL and INTERRUPT handling)
        int currentIdx = (int) state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
        @SuppressWarnings("unchecked")
        List<?> stepsRaw = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());

        // 0. Check CANCEL/CANCEL_ALL — must be before WAITING_QUESTION check
        String classification = (String) state.value(OrchestrationStateKeys.INPUT_CLASSIFICATION).orElse("");
        if ("CANCEL".equals(classification) || "CANCEL_ALL".equals(classification)) {
            Map<String, Object> cancelUpdates = handleCancel(state, stepsRaw, currentIdx, classification);
            passThroughStepThreadMap(state, cancelUpdates);
            return cancelUpdates;
        }

        // 1. 检查 L2 子图 interrupt — 如果有等待问题，暂停编排
        //    Mark current step as INTERRUPTED — critical for NEW_INTENT flow to find it later
        String waitingQuestion = (String) state.value(OrchestrationStateKeys.WAITING_QUESTION).orElse("");
        String interruptionReason = (String) state.value(OrchestrationStateKeys.INTERRUPTION_REASON).orElse("");
        if (waitingQuestion != null && !waitingQuestion.isEmpty()) {
            log.info("[OrchestrationCondition] L2 interrupt detected: question={}, reason={}", waitingQuestion, interruptionReason);
            // Mark current step as INTERRUPTED so NEW_INTENT flow can find it
            OrchestrationStep currentStep = getStep(stepsRaw, currentIdx);
            if (currentStep != null) {
                currentStep.setStatus(StepStatus.INTERRUPTED);
                currentStep.setWaitingQuestion(waitingQuestion);
                // Save l2ThreadId from stepThreadMap to step — survives framework state resets
                @SuppressWarnings("unchecked")
                Map<String, String> stepThreadMap = (Map<String, String>) state.value(OrchestrationStateKeys.L2_STEP_THREAD_MAP).orElse(null);
                if (stepThreadMap != null && currentStep.getStepId() != null) {
                    String l2ThreadId = stepThreadMap.get(currentStep.getStepId());
                    if (l2ThreadId != null && !l2ThreadId.isEmpty()) {
                        currentStep.setL2ThreadId(l2ThreadId);
                        log.info("[OrchestrationCondition] Saved l2ThreadId={} to step stepId={}",
                            l2ThreadId, currentStep.getStepId());
                    }
                }
                updates.put(OrchestrationStateKeys.STEPS, stepsRaw);
                updates.put(OrchestrationStateKeys.WAITING_STEP_ID, currentStep.getStepId());
                log.info("[OrchestrationCondition] Marked step stepId={} as INTERRUPTED, saved waitingQuestion",
                    currentStep.getStepId());
            }
            updates.put(OrchestrationStateKeys.ORCH_STATUS, "WAITING_USER");
            passThroughStepThreadMap(state, updates);
            return updates;
        }

        // FIXME: 死代码 — REROUTE_SIGNAL 全代码库无人写入，此分支永远不会命中。
        // 设计意图可能是预留域切换重路由，但实际 REROUTE 重试由 BankController 在 SSE 层处理。
        // 重构时应评估删除此分支及相关信号定义。
        // 2. Check reroute signal
        String reroute = (String) state.value(OrchestrationStateKeys.REROUTE_SIGNAL).orElse("");
        if (reroute != null && !reroute.isEmpty()) {
            log.info("[OrchestrationCondition.checkAndRoute] Reroute signal detected: {}", reroute);
            passThroughStepThreadMap(state, updates);
            return updates;
        }

        // 3. Collect step results from state for condition evaluation
        Map<String, Object> stepResults = collectStepResults(state);
        log.info("[OrchestrationCondition] stepResults available: keys={}", stepResults.keySet());

        // 3. Mark current step as COMPLETED
        OrchestrationStep currentStep = getStep(stepsRaw, currentIdx);
        if (currentStep != null && currentStep.getStatus() == StepStatus.RUNNING) {
            currentStep.setStatus(StepStatus.COMPLETED);
            log.info("[OrchestrationCondition.checkAndRoute] Step {} (stepId={}) marked COMPLETED",
                currentIdx, currentStep.getStepId());
        }

        // 3.5 Phase 2D: Check conditional answers — evaluate after step completion
        if (currentStep != null) {
            OrchestrationStep conditionalStep = findConditionalAnswerTarget(stepsRaw, currentStep.getStepId(), stepResults);
            if (conditionalStep != null) {
                if (conditionalStep.getStatus() == StepStatus.CANCELLED) {
                    // Condition not met + cancelIfNotMet → step already cancelled in findConditionalAnswerTarget
                    // Fall through to find next step (don't auto-resume, don't pop this cancelled step)
                    log.info("[OrchestrationCondition] Conditional cancel: stepId={} cancelled (condition not met)",
                        conditionalStep.getStepId());
                    updates.put(OrchestrationStateKeys.STEPS, stepsRaw);
                    // Continue to find next PENDING step (skip the cancelled one)
                    // Fall through to step 4 (popTopInterrupted) or step 5 (findNextPendingStep)
                } else {
                    // Condition met → AUTO_RESUME
                    ConditionalAnswer ca = conditionalStep.getConditionalAnswer();
                    log.info("[OrchestrationCondition] Conditional answer met for stepId={}, condition={}, answerIfMet={}",
                        conditionalStep.getStepId(), ca.getCondition(), ca.getAnswerIfMet());
                    // Set AUTO_RESUME signal
                    updates.put(OrchestrationStateKeys.AUTO_RESUME_STEP_ID, conditionalStep.getStepId());
                    updates.put(OrchestrationStateKeys.AUTO_RESUME_ANSWER, ca.getAnswerIfMet());
                    updates.put(OrchestrationStateKeys.LATEST_USER_INPUT, ca.getAnswerIfMet());
                    updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, conditionalStep.getIndex());
                    updates.put(OrchestrationStateKeys.WAITING_QUESTION, "");
                    updates.put(OrchestrationStateKeys.ORCH_STATUS, "EXECUTING");
                    // Clear the conditional answer (consumed)
                    conditionalStep.setConditionalAnswer(null);
                    conditionalStep.setStatus(StepStatus.RUNNING);
                    updates.put(OrchestrationStateKeys.STEPS, stepsRaw);
                    passThroughStepThreadMap(state, updates);
                    return updates;
                }
            }
        }

        // 4. Find next PENDING step (with dependency check) — PRIORITY OVER INTERRUPTED
        // New PENDING steps (from replan) must execute before old INTERRUPTED steps are re-asked.
        // This ensures the user's full request is processed before re-asking old questions.
        int nextIdx = findNextPendingStep(stepsRaw, 0, stepResults);

        // 6. Update state
        updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, nextIdx);
        updates.put(OrchestrationStateKeys.STEP_STATUS, StepStatus.COMPLETED.name());
        updates.put(OrchestrationStateKeys.STEPS, stepsRaw);

        if (nextIdx >= 0) {
            OrchestrationStep nextStep = getStep(stepsRaw, nextIdx);
            String nextAction = nextStep != null ? describeStep(nextStep) : "";
            updates.put(OrchestrationStateKeys.NEXT_ACTION, nextAction);
            updates.put(OrchestrationStateKeys.ORCH_STATUS, "EXECUTING");
            log.info("[OrchestrationCondition.checkAndRoute] Next step: index={} stepId={} domain={}",
                nextIdx, nextStep != null ? nextStep.getStepId() : "none",
                nextStep != null ? nextStep.getDomain() : "none");
        } else {
            // No more PENDING steps — check for INTERRUPTED steps to re-ask
            OrchestrationStep interruptedStep = popTopInterrupted(stepsRaw);
            if (interruptedStep != null) {
                // Supersession check: if a newer step with the same intent has COMPLETED,
                // the INTERRUPTED step is obsolete — cancel it and continue
                boolean superseded = isStepSuperseded(stepsRaw, interruptedStep);
                if (superseded) {
                    log.info("[OrchestrationCondition] INTERRUPTED step {} superseded by newer COMPLETED step with same intent — cancelling",
                        interruptedStep.getStepId());
                    interruptedStep.setStatus(StepStatus.SKIPPED);
                    interruptedStep.setCancelReason("已被新步骤替代");
                    updates.put(OrchestrationStateKeys.STEPS, stepsRaw);
                    passThroughStepThreadMap(state, updates);
                    return updates;  // Re-enter conditionCheckNode to find next step
                }
                // Not superseded — re-ask the question
                log.info("[OrchestrationCondition] Pop INTERRUPTED step → re-ask: stepId={}, waitingQuestion={}",
                    interruptedStep.getStepId(), interruptedStep.getWaitingQuestion());
                updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, interruptedStep.getIndex());
                updates.put(OrchestrationStateKeys.WAITING_QUESTION,
                    interruptedStep.getWaitingQuestion() != null ? interruptedStep.getWaitingQuestion() : "");
                updates.put(OrchestrationStateKeys.ORCH_STATUS, "WAITING_USER");
                updates.put(OrchestrationStateKeys.WAITING_STEP_ID, interruptedStep.getStepId());
                updates.put(OrchestrationStateKeys.STEPS, stepsRaw);
                passThroughStepThreadMap(state, updates);
                return updates;
            }

            updates.put(OrchestrationStateKeys.NEXT_ACTION, "无（全部完成）");
            updates.put(OrchestrationStateKeys.ORCH_STATUS, "DONE");
            log.info("[OrchestrationCondition.checkAndRoute] All steps completed");
        }

        return updates;
    }

    /**
     * Pass through L2_STEP_THREAD_MAP from current state to updates.
     * Framework ReplaceStrategy clears registered keys not in node output,
     * so we must explicitly carry forward any state we want to preserve.
     */
    private void passThroughStepThreadMap(OverAllState state, Map<String, Object> updates) {
        if (!updates.containsKey(OrchestrationStateKeys.L2_STEP_THREAD_MAP)) {
            Object stepThreadMap = state.value(OrchestrationStateKeys.L2_STEP_THREAD_MAP).orElse(null);
            if (stepThreadMap != null) {
                updates.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, stepThreadMap);
            }
        }
    }

    // ==================== Cancel Handling ====================

    /**
     * Handle CANCEL / CANCEL_ALL classification.
     * <ul>
     *   <li>CANCEL: mark INTERRUPTED step(s) as CANCELLED, continue with next PENDING step</li>
     *   <li>CANCEL_ALL: mark all non-COMPLETED steps as CANCELLED, route to DONE</li>
     * </ul>
     */
    private Map<String, Object> handleCancel(OverAllState state, List<?> stepsRaw, int currentIdx, String classification) {
        Map<String, Object> updates = new LinkedHashMap<>();
        boolean cancelAll = "CANCEL_ALL".equals(classification);

        int cancelledCount = 0;
        int remainingCount = 0;

        for (Object obj : stepsRaw) {
            if (!(obj instanceof OrchestrationStep step)) continue;

            if (cancelAll) {
                // Cancel all non-completed/non-skipped steps
                if (step.getStatus() != StepStatus.COMPLETED && step.getStatus() != StepStatus.SKIPPED) {
                    step.setStatus(StepStatus.CANCELLED);
                    step.setCancelReason("用户主动取消");
                    cancelledCount++;
                }
            } else {
                // CANCEL: cancel the INTERRUPTED step(s) only
                if (step.getStatus() == StepStatus.INTERRUPTED) {
                    step.setStatus(StepStatus.CANCELLED);
                    step.setCancelReason("用户主动取消");
                    cancelledCount++;
                } else if (step.getStatus() == StepStatus.PENDING || step.getStatus() == null) {
                    remainingCount++;
                }
            }
        }

        // Clear interrupt state
        updates.put(OrchestrationStateKeys.INPUT_CLASSIFICATION, ""); // consumed one-shot
        updates.put(OrchestrationStateKeys.WAITING_QUESTION, "");
        updates.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
        updates.put(OrchestrationStateKeys.STEPS, stepsRaw);

        if (cancelAll || remainingCount == 0) {
            // All cancelled → DONE
            updates.put(OrchestrationStateKeys.ORCH_STATUS, "DONE");
            updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, -1);
            log.info("[OrchestrationCondition.handleCancel] Cancelled {} steps, no remaining → DONE", cancelledCount);
        } else {
            // Cancel INTERRUPTED, continue with next PENDING step
            Map<String, Object> stepResults = collectStepResults(state);
            int nextIdx = findNextPendingStep(stepsRaw, 0, stepResults);
            if (nextIdx >= 0) {
                updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, nextIdx);
                updates.put(OrchestrationStateKeys.ORCH_STATUS, "EXECUTING");
                OrchestrationStep nextStep = getStep(stepsRaw, nextIdx);
                updates.put(OrchestrationStateKeys.NEXT_ACTION, nextStep != null ? describeStep(nextStep) : "");
                log.info("[OrchestrationCondition.handleCancel] Cancelled INTERRUPTED, continuing with step index={}", nextIdx);
            } else {
                updates.put(OrchestrationStateKeys.ORCH_STATUS, "DONE");
                updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, -1);
                log.info("[OrchestrationCondition.handleCancel] Cancelled INTERRUPTED, no more pending → DONE");
            }
        }

        return updates;
    }

    // ==================== Phase 2D: Conditional Answer Evaluation ====================

    /**
     * Find an INTERRUPTED step whose conditionalAnswer depends on the just-completed stepId,
     * and evaluate the condition.
     *
     * <p>Returns:
     * <ul>
     *   <li>Condition met → step (for AUTO_RESUME)</li>
     *   <li>Condition not met + cancelIfNotMet → step with status CANCELLED</li>
     *   <li>Condition not met + !cancelIfNotMet → null (fall through to popTopInterrupted)</li>
     * </ul>
     */
    private OrchestrationStep findConditionalAnswerTarget(List<?> steps, String completedStepId,
                                                            Map<String, Object> stepResults) {
        for (Object obj : steps) {
            if (!(obj instanceof OrchestrationStep step)) continue;
            if (step.getStatus() != StepStatus.INTERRUPTED) continue;
            ConditionalAnswer ca = step.getConditionalAnswer();
            if (ca == null) continue;
            if (!completedStepId.equals(ca.getDependsOnStepId())) continue;

            // Found a match — evaluate condition
            boolean conditionMet = evaluateCondition(ca.getCondition(), stepResults);
            log.info("[OrchestrationCondition] Conditional answer evaluation: stepId={}, condition='{}', result={}, cancelIfNotMet={}",
                step.getStepId(), ca.getCondition(), conditionMet, ca.isCancelIfNotMet());

            if (conditionMet) {
                return step; // Condition met → auto-resume
            } else if (ca.isCancelIfNotMet()) {
                // Condition not met + "否则就算了" → cancel the step
                step.setStatus(StepStatus.CANCELLED);
                step.setCancelReason("条件不满足: " + ca.getCondition());
                step.setConditionalAnswer(null);
                log.info("[OrchestrationCondition] Condition not met + cancelIfNotMet, cancelled stepId={}, reason={}",
                    step.getStepId(), step.getCancelReason());
                return step; // Return cancelled step so checkAndRoute can handle it
            } else {
                // Condition not met, no cancel → clear conditional answer, fall through to popTopInterrupted
                log.info("[OrchestrationCondition] Condition not met, clearing conditional answer for stepId={}",
                    step.getStepId());
                step.setConditionalAnswer(null);
                return null;
            }
        }
        return null;
    }

    // ==================== INTERRUPTED Step Stack Recovery (LIFO) ====================

    /**
     * Check if an INTERRUPTED step has been superseded by a newer COMPLETED step with the same intent.
     * Example: Old WEALTH_PURCHASE (s-1) is INTERRUPTED. User replans with "买600股".
     * New WEALTH_PURCHASE (s-ins-xxx) executes and COMPLETES. When old s-1 is popped,
     * it's obsolete — the user already bought shares via the new step.
     */
    private boolean isStepSuperseded(List<?> steps, OrchestrationStep interruptedStep) {
        for (Object obj : steps) {
            if (!(obj instanceof OrchestrationStep step)) continue;
            if (step.getIndex() <= interruptedStep.getIndex()) continue;  // only check newer steps
            if (step.getStatus() != StepStatus.COMPLETED) continue;
            if (step.getIntent() != null && step.getIntent().equals(interruptedStep.getIntent())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Find the top INTERRUPTED step (highest level) — stack-based recovery (LIFO).
     * Level 0 = original plan, level 1 = first interruption, level 2 = nested interruption, etc.
     * Resume order: level 2 → level 1 → level 0 (last interrupted, first recovered).
     * Skips steps whose conditionalAnswer is pending evaluation (handled by Phase 2D).
     */
    private OrchestrationStep popTopInterrupted(List<?> steps) {
        OrchestrationStep top = null;
        for (Object obj : steps) {
            if (!(obj instanceof OrchestrationStep step)) continue;
            if (step.getStatus() != StepStatus.INTERRUPTED) continue;
            if (step.getConditionalAnswer() != null) {
                continue;
            }
            if (top == null || step.getLevel() > top.getLevel()) {
                top = step;
            }
        }
        return top;
    }

    // ==================== Dependency Check ====================

    /**
     * Check if a step's dependency is met.
     * @return true if the step has no dependency or its dependency is COMPLETED
     */
    private boolean isDependencyMet(OrchestrationStep step, List<?> allSteps) {
        String dependsOn = step.getDependsOnStepIndex();
        if (dependsOn == null || dependsOn.isEmpty()) {
            return true; // No dependency
        }
        try {
            int depIdx = Integer.parseInt(dependsOn);
            OrchestrationStep depStep = getStep(allSteps, depIdx);
            return depStep != null && depStep.getStatus() == StepStatus.COMPLETED;
        } catch (NumberFormatException e) {
            // If dependsOnStepIndex is a stepId (like "s-0"), look up by stepId
            for (Object obj : allSteps) {
                if (!(obj instanceof OrchestrationStep s)) continue;
                if (dependsOn.equals(s.getStepId())) {
                    return s.getStatus() == StepStatus.COMPLETED;
                }
            }
            log.warn("[OrchestrationCondition] Cannot resolve dependency: dependsOnStepIndex='{}'", dependsOn);
            return false;
        }
    }

    // ==================== Condition Evaluation (existing) ====================

    /**
     * Evaluate a step's condition string (e.g. "余额>50000")
     * Code-first approach: try pattern matching first, LLM fallback later.
     */
    public boolean evaluateCondition(String condition, Map<String, Object> stepResults) {
        if (condition == null || condition.isEmpty()) return true;

        try {
            String trimmed = condition.trim();

            // Normalize Chinese operators to symbolic form
            String normalized = trimmed
                .replaceAll("大于等于|不小于|≥", ">=")
                .replaceAll("小于等于|不超过|不大于|≤", "<=")
                .replaceAll("大于|超过|高于|多于", ">")
                .replaceAll("小于|低于|少于|不足", "<")
                .replaceAll("等于|相等|一样", "==");

            if (normalized.contains(">=")) {
                String[] parts = normalized.split(">=");
                if (parts.length == 2) {
                    double threshold = Double.parseDouble(parts[1].trim().replaceAll("[^0-9.]", ""));
                    return compareStepResults(stepResults, threshold, (val, thresh) -> val >= thresh);
                }
            }

            if (normalized.contains(">")) {
                String[] parts = normalized.split(">");
                if (parts.length == 2) {
                    double threshold = Double.parseDouble(parts[1].trim().replaceAll("[^0-9.]", ""));
                    return compareStepResults(stepResults, threshold, (val, thresh) -> val > thresh);
                }
            }

            if (normalized.contains("<=")) {
                String[] parts = normalized.split("<=");
                if (parts.length == 2) {
                    double threshold = Double.parseDouble(parts[1].trim().replaceAll("[^0-9.]", ""));
                    return compareStepResults(stepResults, threshold, (val, thresh) -> val <= thresh);
                }
            }

            if (normalized.contains("<")) {
                String[] parts = normalized.split("<");
                if (parts.length == 2) {
                    double threshold = Double.parseDouble(parts[1].trim().replaceAll("[^0-9.]", ""));
                    return compareStepResults(stepResults, threshold, (val, thresh) -> val < thresh);
                }
            }

            if (normalized.contains("==")) {
                String[] parts = normalized.split("==");
                if (parts.length == 2) {
                    double threshold = Double.parseDouble(parts[1].trim().replaceAll("[^0-9.]", ""));
                    return compareStepResults(stepResults, threshold, (val, thresh) ->
                        Math.abs(val - thresh) < 0.01);
                }
            }
        } catch (Exception e) {
            log.warn("[OrchestrationCondition.evaluateCondition] Pattern matching failed for condition: {}", condition, e);
        }

        log.info("[OrchestrationCondition.evaluateCondition] Condition '{}' could not be code-evaluated, defaulting to false", condition);
        return false;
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

        if (!anyNumberFound) {
            log.info("[OrchestrationCondition.compareStepResults] No numbers found in step results, defaulting to false");
            return false;
        }

        return false;
    }

    // ==================== Step Results Collection ====================

    /**
     * Collect step results from state for condition evaluation.
     * Gathers both explicit STEP_RESULTS and agent outputKey results (bill_result, transfer_result, etc.).
     */
    private Map<String, Object> collectStepResults(OverAllState state) {
        Map<String, Object> stepResults = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        Map<String, Object> rawResults = (Map<String, Object>) state.value(OrchestrationStateKeys.STEP_RESULTS).orElse(Map.of());
        if (rawResults != null) stepResults.putAll(rawResults);

        // Also collect agent outputKey results (bill_result, transfer_result, etc.)
        for (String key : state.data().keySet()) {
            if (key.endsWith("_result") && !stepResults.containsKey(key)) {
                Object val = state.value(key).orElse(null);
                if (val != null) {
                    stepResults.put(key, val);
                    if (val instanceof org.springframework.ai.chat.messages.Message msg) {
                        stepResults.put(key + "_text", msg.getText());
                    }
                }
            }
        }
        return stepResults;
    }

    // ==================== Step Finding ====================

    /**
     * Find next PENDING step — level-based stack execution (LIFO).
     * 
     * <p>Architecture: uses the existing `level` field for stack-based execution.
     * <ul>
     *   <li>Higher level (newer interruption) PENDING steps execute FIRST</li>
     *   <li>Within the same level, steps execute in index order (same input, sequential)</li>
     *   <li>When all PENDING at higher levels are done, lower-level PENDING steps execute</li>
     *   <li>When all PENDING are done, INTERRUPTED steps are popped (handled by caller)</li>
     * </ul>
     */
    private int findNextPendingStep(List<?> steps, int startIdx, Map<String, Object> stepResults) {
        // 1. Collect all levels that have PENDING steps with met dependencies (descending order)
        java.util.TreeSet<Integer> pendingLevels = new java.util.TreeSet<>(java.util.Collections.reverseOrder());
        for (Object obj : steps) {
            if (!(obj instanceof OrchestrationStep step)) continue;
            if (step.getStatus() != StepStatus.PENDING && step.getStatus() != null) continue;
            if (!isDependencyMet(step, steps)) continue;
            pendingLevels.add(step.getLevel());
        }

        // 2. Try each level from highest to lowest — stack-based (LIFO)
        for (int level : pendingLevels) {
            for (int i = 0; i < steps.size(); i++) {
                OrchestrationStep step = getStep(steps, i);
                if (step == null) continue;
                if (step.getStatus() != StepStatus.PENDING && step.getStatus() != null) continue;
                if (step.getLevel() != level) continue;
                if (!isDependencyMet(step, steps)) {
                    log.info("[OrchestrationCondition.findNextPendingStep] Step {} (stepId={}) SKIPPED — dependency not met (dependsOnStepIndex={})",
                        i, step.getStepId(), step.getDependsOnStepIndex());
                    continue;
                }
                if (evaluateCondition(step.getCondition(), stepResults)) {
                    log.info("[OrchestrationCondition.findNextPendingStep] Found PENDING step: index={} level={} stepId={} domain={}",
                        i, level, step.getStepId(), step.getDomain());
                    return i;
                } else {
                    step.setStatus(StepStatus.SKIPPED);
                    log.info("[OrchestrationCondition.findNextPendingStep] Step {} SKIPPED (condition not met: {})",
                        i, step.getCondition());
                }
            }
        }
        return -1;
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
