package com.mobileagent.app.orchestration;

import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Replan Intent Merge — replaces SKIPPED with MERGE for same-intent PENDING steps.
 *
 * <p>When replanning, if a new step has the same intent as an existing PENDING step,
 * the new step's info is MERGED into the old step, rather than SKIPPING the old step.
 * This preserves l2ThreadId (for L2 subgraph resume) and accumulated context.
 *
 * <p>Aligns REPLANNING path with decomposeByIntent's INSERT→MERGE semantics (AGENTS.md compliance).
 */
@Slf4j
@Component
public class ReplanMergeStrategy {

    /**
     * Result of merge operation — which new steps to discard and where they map.
     */
    public record MergeResult(
        Set<String> discardedNewStepIds,
        Map<String, String> discardedNewStepIdToOldStepId  // new stepId → old stepId
    ) {}

    /**
     * Merge same-intent new steps into existing PENDING steps.
     *
     * <p>IMPORTANT: newSteps must already have stepIds assigned (pre-assign before calling this).
     *
     * @param newSteps     Newly planned steps (must have stepIds assigned)
     * @param existingSteps Existing steps in the merged list (mutable — old steps may be modified)
     * @return MergeResult indicating which new steps to discard
     */
    public MergeResult mergeSameIntentSteps(List<OrchestrationStep> newSteps, List<Object> existingSteps) {
        Set<String> discardedNewStepIds = new LinkedHashSet<>();
        Map<String, String> discardedToOldStepId = new LinkedHashMap<>();

        for (OrchestrationStep newStep : newSteps) {
            OrchestrationStep matchedOldStep = null;

            for (Object obj : existingSteps) {
                if (obj instanceof OrchestrationStep oldStep
                        && oldStep.getStatus() == StepStatus.PENDING
                        && oldStep.getIntent() != null
                        && oldStep.getIntent().equals(newStep.getIntent())) {
                    matchedOldStep = oldStep;
                    break;
                }
            }

            if (matchedOldStep != null) {
                // Intent Merge: merge new info into old step
                String existingInput = matchedOldStep.getRewrittenInput();
                String newInput = newStep.getRewrittenInput();

                // Same semantics as applyDecomposeOperations MERGE (line 666-681)
                if (newInput != null && !newInput.isBlank()) {
                    if (existingInput == null || existingInput.isEmpty()) {
                        matchedOldStep.setRewrittenInput(newInput);
                    } else if (!existingInput.contains(newInput) && !newInput.contains(existingInput)) {
                        // Semantic merge: existing provides context, new provides update
                        matchedOldStep.setRewrittenInput(existingInput + "，" + newInput);
                    }
                    // else: one contains the other — keep the richer one (existing, since it may have L1 context)
                }

                // Transfer condition: if new step has one but old doesn't
                if ((matchedOldStep.getCondition() == null || matchedOldStep.getCondition().isEmpty())
                        && newStep.getCondition() != null && !newStep.getCondition().isEmpty()) {
                    matchedOldStep.setCondition(newStep.getCondition());
                    log.info("[ReplanMergeStrategy] Transferred condition to old step: stepId={}, condition={}",
                        matchedOldStep.getStepId(), newStep.getCondition());
                }

                // Transfer dependsOnStepIds: if new step has deps but old doesn't
                // NOTE: these are still in original plan index format, will be remapped later
                if ((matchedOldStep.getDependsOnStepIds() == null || matchedOldStep.getDependsOnStepIds().isEmpty())
                        && newStep.getDependsOnStepIds() != null && !newStep.getDependsOnStepIds().isEmpty()) {
                    matchedOldStep.setDependsOnStepIds(newStep.getDependsOnStepIds());
                    log.info("[ReplanMergeStrategy] Transferred dependsOnStepIds to old step: stepId={}, dependsOn={}",
                        matchedOldStep.getStepId(), newStep.getDependsOnStepIds());
                }

                // IMPORTANT: l2ThreadId, waitingQuestion, waitingStepId are PRESERVED on matchedOldStep
                // — not overwritten by new step (new step has none of these)

                discardedNewStepIds.add(newStep.getStepId());
                discardedToOldStepId.put(newStep.getStepId(), matchedOldStep.getStepId());

                log.info("[ReplanMergeStrategy] Intent Merge: intent={}, oldStepId={}, newStepId={}, mergedInput='{}'",
                    newStep.getIntent(), matchedOldStep.getStepId(), newStep.getStepId(), matchedOldStep.getRewrittenInput());
            }
        }

        return new MergeResult(discardedNewStepIds, discardedToOldStepId);
    }
}
