package com.mobileagent.app.orchestration;

import com.mobileagent.app.orchestration.condition.ConditionEvaluator;
import com.mobileagent.app.orchestration.condition.ConditionResult;
import com.mobileagent.app.orchestration.listener.StepLifecycleEventEmitter;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * Step router — extracted from OrchestrationCondition (God Class decomposition).
 *
 * <p>Owns ALL step routing/finding logic: advancing to the next PENDING step,
 * LIFO recovery of INTERRUPTED steps, dependency resolution, and condition-aware
 * step selection.
 *
 * <h3>Dependencies</h3>
 * <ul>
 *   <li>{@link ConditionEvaluator} — evaluates step conditions during PENDING step search</li>
 *   <li>{@link StepLifecycleEventEmitter} — emits SSE INTERRUPTED event when popping
 *       an INTERRUPTED step for re-ask</li>
 * </ul>
 *
 * <h3>Static imports (no injection)</h3>
 * <ul>
 *   <li>{@link StepFinder#findById} — dependency lookup</li>
 *   <li>{@link StepFinder#findAtIndex} — index-based step access</li>
 *   <li>{@link StepFinder#stream} — streaming OrchestrationStep entries from List&lt;Object&gt;</li>
 * </ul>
 */
@Slf4j
@Component
public class StepRouter {

    private final ConditionEvaluator conditionEvaluator;
    private final StepLifecycleEventEmitter sseEmitter;

    public StepRouter(ConditionEvaluator conditionEvaluator,
                      StepLifecycleEventEmitter sseEmitter) {
        this.conditionEvaluator = conditionEvaluator;
        this.sseEmitter = sseEmitter;
    }

    /**
     * 推进下一步 — 查找下一个 PENDING 步骤，更新 CURRENT_STEP_INDEX。
     * 若无 PENDING 步骤，弹出 INTERRUPTED 步骤重问或标记 DONE。
     */
    public void advanceToNextStep(List<Object> stepsRaw, OrchestrationStep currentStep,
                                   Map<String, Object> stepResults, String threadId,
                                   Map<String, Object> updates) {
        int nextIdx = findNextPendingStep(stepsRaw, stepResults);

        // ★ 推进 CURRENT_STEP_INDEX（SSE 事件已在上文发射）
        updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, nextIdx);
        updates.put(OrchestrationStateKeys.STEP_STATUS, StepStatus.COMPLETED.name());
        updates.put(OrchestrationStateKeys.STEPS, stepsRaw);

        if (nextIdx >= 0) {
            OrchestrationStep nextStep = StepFinder.findAtIndex(stepsRaw, nextIdx).orElse(null);
            String nextAction = nextStep != null ? nextStep.describe() : "";
            updates.put(OrchestrationStateKeys.NEXT_ACTION, nextAction);
            updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.EXECUTING.name());
            log.info("[StepRouter.advanceToNextStep] Next step: index={} stepId={} domain={}",
                nextIdx, nextStep != null ? nextStep.getStepId() : "none",
                nextStep != null ? nextStep.getDomain() : "none");
        } else {
            // 没有 PENDING 步骤 — 检查是否有 INTERRUPTED 步骤需要重新询问
            OrchestrationStep interruptedStep = popTopInterrupted(stepsRaw);
            if (interruptedStep != null) {
                String reAskQuestion = interruptedStep.getWaitingQuestion() != null ? interruptedStep.getWaitingQuestion() : "";
                log.info("[StepRouter.advanceToNextStep] Pop INTERRUPTED step → re-ask: stepId={}, waitingQuestion={}",
                    interruptedStep.getStepId(), reAskQuestion);
                updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, interruptedStep.getIndex());
                updates.put(OrchestrationStateKeys.WAITING_QUESTION, reAskQuestion);
                updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.WAITING_USER.name());
                updates.put(OrchestrationStateKeys.WAITING_STEP_ID, interruptedStep.getStepId());
                updates.put(OrchestrationStateKeys.STEPS, stepsRaw);
                // ★ SSE INTERRUPTED (re-ask) — 弹出旧中断步骤时也需要通知前端
                sseEmitter.emitStepInterrupted(threadId, interruptedStep, reAskQuestion);
                return;
            }

            updates.put(OrchestrationStateKeys.NEXT_ACTION, "无（全部完成）");
            updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.DONE.name());
            log.info("[StepRouter.advanceToNextStep] All steps completed");
        }
    }

    // ==================== INTERRUPTED Step Stack Recovery (LIFO) ====================

    /**
     * Find the top INTERRUPTED step (highest index) — stack-based recovery (LIFO by index).
     * DecomposeByIntent refactor: no level system. Resume order: highest index first
     * (last inserted → first recovered).
     * Skips steps whose conditionalAnswer is pending evaluation (handled by Phase 2D).
     */
    OrchestrationStep popTopInterrupted(List<Object> steps) {
        OrchestrationStep top = null;
        for (OrchestrationStep step : StepFinder.stream(steps).toList()) {
            if (step.getStatus() != StepStatus.INTERRUPTED) continue;
            if (step.getConditionalAnswer() != null) {
                continue;
            }
            if (top == null || step.getIndex() > top.getIndex()) {
                top = step;
            }
        }
        return top;
    }

    // ==================== Dependency Check ====================

    /**
     * Check if a step's dependency is met.
     * Supports comma-separated dependsOnStepIds (e.g., "1,2" or "s-0,s-1").
     * ALL dependencies must be in a terminal state (COMPLETED, SKIPPED, or CANCELLED)
     * for the step to proceed.
     *
     * <p><b>Aligned with {@code ConditionEvaluator.areAllDependenciesMet}</b>:
     * both methods include CANCELLED as resolved. The semantic difference is that
     * routing past a CANCELLED dependency simply skips (no result data needed),
     * while condition evaluation on a CANCELLED dependency returns NOT_EVALUABLE
     * (no result data to evaluate against), which clears conditionalAnswer and
     * prevents deadlock.
     *
     * @return true if the step has no dependency or ALL its dependencies are resolved
     */
    boolean isDependencyMet(OrchestrationStep step, List<Object> allSteps) {
        String dependsOn = step.getDependsOnStepIds();
        if (dependsOn == null || dependsOn.isEmpty()) {
            return true; // No dependency
        }
        String[] depIdentifiers = dependsOn.split("\\s*,\\s*");
        for (String depId : depIdentifiers) {
            if (depId.isEmpty()) continue;
            OrchestrationStep depStep = StepFinder.findById(allSteps, depId).orElse(null);
            if (depStep == null
                    || (depStep.getStatus() != StepStatus.COMPLETED
                        && depStep.getStatus() != StepStatus.SKIPPED
                        && depStep.getStatus() != StepStatus.CANCELLED)) {
                return false; // At least one dependency not resolved
            }
        }
        return true; // All dependencies resolved
    }

    // ==================== Step Finding ====================

    /**
     * Find next PENDING step — simple index order (no level system).
     *
     * <p>DecomposeByIntent refactor: level system removed. Steps execute in index order.
     * <ul>
     *   <li>PENDING steps execute in ascending index order</li>
     *   <li>Dependency check: dependsOnStepIds must be COMPLETED before step can execute</li>
     *   <li>Condition evaluation: scoped to depended-on step's result only (not ALL results)</li>
     *   <li>Condition not met → SKIPPED</li>
     * </ul>
     */
    public int findNextPendingStep(List<Object> steps, Map<String, Object> stepResults) {
        for (int i = 0; i < steps.size(); i++) {
            OrchestrationStep step = StepFinder.findAtIndex(steps, i).orElse(null);
            if (step == null) continue;
            if (step.getStatus() != StepStatus.PENDING && step.getStatus() != null) continue;
            if (!isDependencyMet(step, steps)) {
                log.info("[StepRouter.findNextPendingStep] Step {} (stepId={}) SKIPPED — dependency not met (dependsOnStepIds={})",
                    i, step.getStepId(), step.getDependsOnStepIds());
                continue;
            }
            ConditionResult result = conditionEvaluator.evaluateStepCondition(step, steps, stepResults);
            if (result == ConditionResult.MET) {
                log.info("[StepRouter.findNextPendingStep] Found PENDING step: index={} stepId={} domain={}",
                    i, step.getStepId(), step.getDomain());
                return i;
            } else if (result == ConditionResult.NOT_EVALUABLE) {
                // NOT_EVALUABLE: leave step PENDING (do NOT mark SKIPPED — data may become available later).
                // Consistent with collapseRedundantConditionSteps which also leaves NOT_EVALUABLE steps PENDING.
                // If this is the only remaining step, findNextPendingStep returns -1 → popTopInterrupted or DONE.
                log.warn("[StepRouter.findNextPendingStep] Step {} NOT_EVALUABLE — condition data unavailable, leaving PENDING: {}",
                    i, step.getCondition());
            } else {
                step.setStatus(StepStatus.SKIPPED);
                log.info("[StepRouter.findNextPendingStep] Step {} SKIPPED (condition not met: {})",
                    i, step.getCondition());
            }
        }
        return -1;
    }
}
