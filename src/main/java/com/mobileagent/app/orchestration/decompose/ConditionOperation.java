package com.mobileagent.app.orchestration.decompose;

import com.mobileagent.app.orchestration.model.ConditionalAnswer;
import com.mobileagent.app.orchestration.model.DecomposeOperation;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Strategy for CONDITION operations (Pass 2).
 *
 * <p>CONDITION = ANSWER + ConditionalAnswer.
 *
 * <p>For op.getOrder() <= 1:
 * <ul>
 *   <li>Same as AnswerOperation for the rewrittenInput update (Skill Q&A vs L2 replace)</li>
 *   <li>Additionally: set ConditionalAnswer on interruptedStep:
 *     <ul>
 *       <li>condition = op.getCondition()</li>
 *       <li>answerIfMet = op.getContent()</li>
 *       <li>cancelIfNotMet = false</li>
 *       <li>dependsOnStepId = resolveDependsOnStepId(op.getDependsOnIntent())</li>
 *     </ul>
 *   </li>
 * </ul>
 *
 * <p>For op.getOrder() > 1:
 * <ul>
 *   <li>Set ConditionalAnswer on interruptedStep:
 *     <ul>
 *       <li>condition = op.getCondition() (NOT null — this is the key difference from ANSWER order>1)</li>
 *       <li>answerIfMet = op.getContent()</li>
 *       <li>cancelIfNotMet = false</li>
 *       <li>dependsOnStepId = resolveDependsOnStepId(op.getDependsOnIntent()), fallback to last inserted stepId</li>
 *     </ul>
 *   </li>
 *   <li>Also update rewrittenInput with op.getContent()</li>
 * </ul>
 *
 * <p>NOTE: The main difference between ConditionOperation and AnswerOperation is that
 * ConditionOperation ALWAYS sets ConditionalAnswer (for both order<=1 and order>1),
 * while AnswerOperation only sets ConditionalAnswer for order>1.
 */
@Slf4j
@Component
public class ConditionOperation implements DecomposeOperationStrategy {

    @Override
    public String type() {
        return "CONDITION";
    }

    @Override
    public int pass() {
        return 2;
    }

    @Override
    public void apply(DecomposeOperation op, DecomposeContext context) {
        OrchestrationStep interruptedStep = context.getInterruptedStep();

        // Validate: CONDITION intent must match the interrupted step's intent
        if (interruptedStep != null && op.getIntent() != null
                && !op.getIntent().equals(interruptedStep.getIntent())) {
            log.warn("[OrchestrationAgent.applyDecomposeOperations] CONDITION intent={} does not match interrupted step intent={}, skipping",
                op.getIntent(), interruptedStep.getIntent());
            return;
        }

        if (op.getOrder() <= 1) {
            // Immediate answer — set LATEST_USER_INPUT=content, CURRENT_STEP_INDEX=INTERRUPTED step's index
            context.setAnswerContent(op.getContent());
            context.setHasImmediateAnswer(true);
            // Update INTERRUPTED step's rewrittenInput with answer content
            // (StepPreparator reads rewrittenInput, not LATEST_USER_INPUT)
            log.info("[OrchestrationAgent.applyDecomposeOperations] ANSWER order=1: interruptedStep={}, stepId={}, intent={}, l2ThreadId={}, waitingQuestion={}, op.content='{}'",
                interruptedStep != null, interruptedStep != null ? interruptedStep.getStepId() : "null",
                interruptedStep != null ? interruptedStep.getIntent() : "null",
                interruptedStep != null ? interruptedStep.getL2ThreadId() : "null",
                interruptedStep != null ? interruptedStep.getWaitingQuestion() : "null",
                op.getContent());
            if (interruptedStep != null && op.getContent() != null) {
                // Skill steps (no L2 subgraph): accumulate Q&A history for multi-round ask_user.
                // L2 steps: replace rewrittenInput (L2 subgraph has its own checkpoint/resume context).
                // Distinction: step.stepType == SKILL → Skill step, L2 → L2 step.
                String currentQuestion = interruptedStep.getWaitingQuestion();
                String oldRewrittenInput = interruptedStep.getRewrittenInput();

                if (interruptedStep.getStepType() == StepType.SKILL && currentQuestion != null && !currentQuestion.isEmpty()) {
                    // Skill step with ask_user: accumulate Q&A so ReactAgent sees full history on resume
                    String qaEntry = currentQuestion + " → " + op.getContent();
                    String existingInput = interruptedStep.getRewrittenInput();
                    if (existingInput != null && existingInput.contains(" → ")) {
                        // Already has accumulated Q&A entries, append new entry
                        interruptedStep.setRewrittenInput(existingInput + "\n" + qaEntry);
                    } else {
                        // First round: start Q&A accumulation
                        interruptedStep.setRewrittenInput(qaEntry);
                    }
                    log.info("[OrchestrationAgent] Skill step Q&A accumulated: stepId={}, entry={}",
                        interruptedStep.getStepId(), qaEntry);
                } else {
                    // L2 step or no waitingQuestion: replace as before
                    interruptedStep.setRewrittenInput(op.getContent());
                    log.info("[OrchestrationAgent] L2 step setRewrittenInput: stepId={}, oldInput='{}', newInput='{}'",
                        interruptedStep.getStepId(), oldRewrittenInput, op.getContent());
                }
            }
            // For CONDITION, also set ConditionalAnswer on INTERRUPTED step
            if (interruptedStep != null) {
                ConditionalAnswer ca = new ConditionalAnswer();
                ca.setCondition(op.getCondition());
                ca.setAnswerIfMet(op.getContent());
                ca.setCancelIfNotMet(false);
                String depStepId = context.resolveDependsOnStepId(op.getDependsOnIntent());
                ca.setDependsOnStepId(depStepId);
                interruptedStep.setConditionalAnswer(ca);
                log.info("[OrchestrationAgent.applyDecomposeOperations] Set ConditionalAnswer on stepId={}: condition={}, answerIfMet={}, dependsOnStepId={}",
                    interruptedStep.getStepId(), ca.getCondition(), ca.getAnswerIfMet(), ca.getDependsOnStepId());
            }
        } else {
            // Delayed answer (order>1)
            if (interruptedStep != null) {
                // Always use ConditionalAnswer mechanism — even for unconditional answers.
                // condition=null means condition is always met (evaluateCondition returns true).
                // dependsOnStepId points to the last INSERT step, so the answer is
                // applied when that step completes (PENDING steps run before INTERRUPTED).
                ConditionalAnswer ca = new ConditionalAnswer();
                ca.setCondition(op.getCondition());  // NOT null for CONDITION — this is the key difference from ANSWER order>1
                ca.setAnswerIfMet(op.getContent());
                ca.setCancelIfNotMet(false);
                // Resolve dependsOnStepId: use op's dependsOnIntent if provided,
                // otherwise default to the LAST inserted step
                String depStepId = context.resolveDependsOnStepId(op.getDependsOnIntent());
                if (depStepId == null && !context.getInsertedIntentToStepId().isEmpty()) {
                    // No explicit dependsOnIntent — depend on last INSERT step
                    String lastInsertedStepId = context.getInsertedIntentToStepId().values().stream()
                        .reduce((first, second) -> second).orElse(null);
                    depStepId = lastInsertedStepId;
                }
                ca.setDependsOnStepId(depStepId);
                interruptedStep.setConditionalAnswer(ca);
                // Also update rewrittenInput so StepPreparator has the answer
                if (op.getContent() != null) {
                    interruptedStep.setRewrittenInput(op.getContent());
                }
                log.info("[OrchestrationAgent.applyDecomposeOperations] Delayed answer (condition={}): stepId={}, answerIfMet={}, dependsOnStepId={}",
                    op.getCondition(), interruptedStep.getStepId(), ca.getAnswerIfMet(), ca.getDependsOnStepId());
            }
        }
    }
}
