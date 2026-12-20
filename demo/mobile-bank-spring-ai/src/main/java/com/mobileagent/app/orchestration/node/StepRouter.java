package com.mobileagent.app.orchestration.node;

import com.mobileagent.app.orchestration.node.condition.ConditionEvaluator;
import com.mobileagent.app.orchestration.node.condition.ConditionResult;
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
 *   <li>{@link StepFinder#areDependenciesResolved} — dependency resolution check
 *       (single canonical implementation, shared with ConditionEvaluator)</li>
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
            log.info("[StepRouter.advanceToNextStep] Next step: index={} stepId={} domain={} intent={}",
                nextIdx, nextStep != null ? nextStep.getStepId() : "none",
                nextStep != null ? nextStep.getDomain() : "none",
                nextStep != null ? nextStep.getIntent() : "none");
            // Diagnostic: dump all steps after routing decision
            for (OrchestrationStep s : StepFinder.stream(stepsRaw).toList()) {
                log.debug("[StepRouter.advanceToNextStep]   step[{}] id={} intent={} status={} insertBefore={}",
                    s.getIndex(), s.getStepId(), s.getIntent(), s.getStatus(), s.isInsertBefore());
            }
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

    // ==================== Step Finding ====================

    /**
     * Find next PENDING step — simple index order (no level system).
     *
     * <p>DecomposeByIntent refactor: level system removed. Steps execute in index order.
     * <ul>
     *   <li>PENDING steps execute in ascending index order</li>
     *   <li>Dependency check: dependsOnStepIds must be resolved (COMPLETED, SKIPPED, or
     *       CANCELLED) before step can execute — via {@link StepFinder#areDependenciesResolved}</li>
     *   <li>Condition evaluation: scoped to depended-on step's result only (not ALL results)</li>
     *   <li>Condition not met → SKIPPED</li>
     * </ul>
     */
    public int findNextPendingStep(List<Object> steps, Map<String, Object> stepResults) {
        // Two distinct ordering mechanisms (NOT redundant — different invariants):
        // 1. dependsOnStepIds: "I need your DATA before I can run" — data dependency
        // 2. interruptedFloor:  "I can't PROCEED past you until you're resolved" — temporal barrier
        // insertBefore=true exempts from #2 because INSERT BEFORE steps are supposed to
        // execute before the interrupted step resumes (that's the whole point of "打岔").
        //
        // Find the lowest index among INTERRUPTED steps — steps after it should not execute
        // until the interrupted step completes (time-ordering: "然后" means after).
        int interruptedFloor = Integer.MAX_VALUE;
        for (OrchestrationStep s : StepFinder.stream(steps).toList()) {
            if (s.getStatus() == StepStatus.INTERRUPTED && s.getIndex() < interruptedFloor) {
                interruptedFloor = s.getIndex();
            }
        }
        if (interruptedFloor != Integer.MAX_VALUE) {
            log.info("[StepRouter.findNextPendingStep] interruptedFloor={} (lowest INTERRUPTED step index)", interruptedFloor);
        }

        for (int i = 0; i < steps.size(); i++) {
            OrchestrationStep step = StepFinder.findAtIndex(steps, i).orElse(null);
            if (step == null) continue;
            if (step.getStatus() != StepStatus.PENDING && step.getStatus() != null) continue;

            // Skip PENDING steps whose index is after an INTERRUPTED step —
            // the interrupted step must complete first (time-ordering constraint).
            // EXCEPTION: INSERT BEFORE (打岔) steps are exempt — they execute
            // BEFORE the INTERRUPTED step resumes, so interruptedFloor doesn't apply.
            if (interruptedFloor != Integer.MAX_VALUE && step.getIndex() > interruptedFloor
                    && !step.isInsertBefore()) {
	                log.info("[StepRouter.findNextPendingStep] Step {} (stepId={}, intent={}) DEFERRED — insertBefore={}, INTERRUPTED step at index={} must complete first",
                    i, step.getStepId(), step.getIntent(), step.isInsertBefore(), interruptedFloor);
                continue;
            }

            if (!StepFinder.areDependenciesResolved(step.getDependsOnStepIds(), steps)) {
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
