package com.mobileagent.app.orchestration.decompose;

import com.mobileagent.app.orchestration.model.ConditionalAnswer;
import com.mobileagent.app.orchestration.model.DecomposeOperation;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import lombok.extern.slf4j.Slf4j;

/**
 * Shared helper methods for decompose operation strategies.
 *
 * <p>Contains logic extracted from multiple strategy implementations
 * (AnswerOperation, ConditionOperation) to eliminate duplication while
 * keeping strategy classes focused on their specific orchestration logic.
 */
@Slf4j
final class DecomposeStrategyHelper {

    private DecomposeStrategyHelper() {}

    /**
     * Apply a delayed answer (order > 1) to the interrupted step.
     *
     * <p>Constructs a {@link ConditionalAnswer}, attaches it to the interrupted step,
     * and updates rewrittenInput. Shared by both {@code AnswerOperation} and
     * {@code ConditionOperation} for the order > 1 path.
     *
     * <p>The delayed-answer path is byte-for-byte identical between the two strategies
     * except for the log tag, which is passed via {@code logTag}.
     *
     * @param op the decompose operation (condition may be null for ANSWER, non-null for CONDITION)
     * @param interruptedStep the currently interrupted step (no-op if null)
     * @param context the decompose context
     * @param logTag log tag string (e.g., "AnswerOperation" or "ConditionOperation")
     */
    static void applyDelayedAnswer(DecomposeOperation op, OrchestrationStep interruptedStep,
                                    DecomposeContext context, String logTag) {
        if (interruptedStep == null) return;
        // Always use ConditionalAnswer mechanism — even for unconditional answers.
        // condition=null means condition is always met (evaluateCondition returns true).
        // dependsOnStepId points to the first INSERT BEFORE step, so the answer is
        // applied when that step completes (PENDING steps run before INTERRUPTED).
        ConditionalAnswer ca = new ConditionalAnswer();
        ca.setCondition(op.getCondition());  // null for ANSWER → always met; non-null for CONDITION
        ca.setAnswerIfMet(op.getContent());
        ca.setCancelIfNotMet(false);
        // Resolve dependsOnStepId: use op's dependsOnIntent if provided,
        // otherwise default to the FIRST inserted step (not last — under interruptedFloor,
        // only the first INSERT can execute before the INTERRUPTED step resumes;
        // a LAST INSERT fallback creates deadlocks with multiple INSERTs).
        // Use firstInsertIndex (not findFirst on the map) to avoid duplicate-intent overwrite bug.
        String depStepId = context.resolveDependsOnStepId(op.getDependsOnIntent());
        if (depStepId == null && context.getFirstInsertIndex() >= 0) {
            String firstInsertStepId = com.mobileagent.app.orchestration.model.StepFinder
                .findAtIndex(context.getStepsMutable(), context.getFirstInsertIndex())
                .map(com.mobileagent.app.orchestration.model.OrchestrationStep::getStepId).orElse(null);
            depStepId = firstInsertStepId;
        }
        ca.setDependsOnStepId(depStepId);
        interruptedStep.setConditionalAnswer(ca);
        // Also update rewrittenInput so StepPreparator has the answer
        if (op.getContent() != null) {
            interruptedStep.setRewrittenInput(op.getContent());
        }
        log.info("[{}] Delayed answer (condition={}): stepId={}, answerIfMet={}, dependsOnStepId={}",
            logTag, op.getCondition(), interruptedStep.getStepId(), ca.getAnswerIfMet(), ca.getDependsOnStepId());
    }
}
