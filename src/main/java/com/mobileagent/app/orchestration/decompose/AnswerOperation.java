package com.mobileagent.app.orchestration.decompose;

import com.mobileagent.app.orchestration.model.ConditionalAnswer;
import com.mobileagent.app.orchestration.model.DecomposeOperation;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Strategy for ANSWER operations (Pass 2).
 *
 * <p>Validation: if interruptedStep != null and op.getIntent() != null and
 * !op.getIntent().equals(interruptedStep.getIntent()) → skip with warn log.
 *
 * <p>For op.getOrder() <= 1 (immediate answer):
 * <ul>
 *   <li>Set context.setAnswerContent(op.getContent())</li>
 *   <li>Set context.setHasImmediateAnswer(true)</li>
 *   <li>If interruptedStep != null and op.getContent() != null:
 *     <ul>
 *       <li>If interruptedStep.getStepType() == StepType.SKILL and currentQuestion is not empty:
 *         Q&A accumulation: build "Q → A" entry, append to existing rewrittenInput</li>
 *       <li>Else (L2 step or no question): Replace: interruptedStep.setRewrittenInput(op.getContent())</li>
 *     </ul>
 *   </li>
 * </ul>
 *
 * <p>For op.getOrder() > 1 (delayed answer):
 * <ul>
 *   <li>Set ConditionalAnswer on interruptedStep:
 *     <ul>
 *       <li>condition = null (unconditional → always met)</li>
 *       <li>answerIfMet = op.getContent()</li>
 *       <li>cancelIfNotMet = false</li>
 *       <li>dependsOnStepId = resolveDependsOnStepId(op.getDependsOnIntent()), fallback to last inserted stepId</li>
 *     </ul>
 *   </li>
 *   <li>Also update rewrittenInput with op.getContent()</li>
 * </ul>
 */
@Slf4j
@Component
public class AnswerOperation implements DecomposeOperationStrategy {

    @Override
    public String type() {
        return "ANSWER";
    }

    @Override
    public int pass() {
        return 2;
    }

    @Override
    public void apply(DecomposeOperation op, DecomposeContext context) {
        OrchestrationStep interruptedStep = context.getInterruptedStep();

        // Validate: ANSWER intent must match the interrupted step's intent
        if (interruptedStep != null && op.getIntent() != null
                && !op.getIntent().equals(interruptedStep.getIntent())) {
            log.warn("[OrchestrationAgent.applyDecomposeOperations] ANSWER intent={} does not match interrupted step intent={}, skipping",
                op.getIntent(), interruptedStep.getIntent());
            return;
        }

        if (op.getOrder() <= 1) {
            // Immediate answer — resume INTERRUPTED step directly with answer content.
            // The LLM's order field determines sequencing: order=1 means "execute first, before INSERTs".
            // If the user says "转5000，然后查收入" → ANSWER order=1 (execute first), INSERT order=2 (after).
            // If the user says "查收入，然后买600股" → ANSWER order>1 (delayed, INSERTs first).
            // Trust the LLM's order assignment; do not override it based on INSERT presence.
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
        } else {
            // Delayed answer (order>1) — INSERTs execute first, INTERRUPTED auto-resumes after
            if (interruptedStep != null) {
                // Always use ConditionalAnswer mechanism — even for unconditional answers.
                // condition=null means condition is always met (evaluateCondition returns true).
                // dependsOnStepId points to the last INSERT step, so the answer is
                // applied when that step completes (PENDING steps run before INTERRUPTED).
                ConditionalAnswer ca = new ConditionalAnswer();
                ca.setCondition(op.getCondition());  // null for unconditional → always met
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
