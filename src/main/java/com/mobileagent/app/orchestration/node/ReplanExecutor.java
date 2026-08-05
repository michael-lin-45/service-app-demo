package com.mobileagent.app.orchestration.node;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepIdGenerator;
import com.mobileagent.app.orchestration.model.StepStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Executes the REPLANNING branch of step preparation.
 *
 * <p>When {@code orchStatus == REPLANNING} and {@code orch_plan} is present, this component:
 * <ol>
 *   <li>Parses new plan steps from orch_plan (via {@link PlanParser})</li>
 *   <li>Pre-assigns stepIds to new steps</li>
 *   <li>Calls {@link ReplanMergeStrategy#mergeSameIntentSteps} for Intent Merge
 *       (merges same-intent new steps into existing PENDING steps instead of skipping)</li>
 *   <li>Builds {@code origIndexToNewStepId} mapping for dependsOn remapping</li>
 *   <li>Adds non-discarded steps to merged list, remapping dependsOnStepIds</li>
 *   <li>Reassigns indices for contiguous sequence</li>
 *   <li>Finds the first step to execute (discarded-first-step fallback)</li>
 *   <li>Prepares the first step (sets RUNNING, enriches input via {@link StepInputEnricher}, writes updates)</li>
 * </ol>
 *
 * <p>Extracted from {@link StepPreparator} to isolate the REPLANNING flow as a single responsibility.
 * The two classes operate at different abstraction levels:
 * {@link ReplanMergeStrategy} handles the "same-intent merge" sub-operation,
 * while this class orchestrates the full REPLANNING branch using that strategy.
 *
 * <p>Return contract for {@link #handleReplanning}:
 * <ul>
 *   <li>Returns the full {@code updates} map (non-empty) if REPLANNING condition is met
 *       — includes the abort case (no steps parsed) which returns {@code ORCH_STATUS=DONE}</li>
 *   <li>Returns {@link Map#of()} (empty) if REPLANNING condition is NOT met
 *       ({@code orchStatus != REPLANNING} or no {@code orch_plan}) — caller continues</li>
 * </ul>
 */
@Slf4j
@Component
public class ReplanExecutor {

    private final PlanParser planParser;
    private final ReplanMergeStrategy replanMergeStrategy;
    private final StepInputEnricher stepInputEnricher;

    public ReplanExecutor(PlanParser planParser,
                          ReplanMergeStrategy replanMergeStrategy,
                          StepInputEnricher stepInputEnricher) {
        this.planParser = planParser;
        this.replanMergeStrategy = replanMergeStrategy;
        this.stepInputEnricher = stepInputEnricher;
    }

    /**
     * Handle the REPLANNING branch of step preparation.
     *
     * <p>Encapsulates all logic that was previously inline in
     * {@code StepPreparator.prepareStep()} lines 76-211.
     *
     * @param state          Current OverAllState
     * @param existingSteps  Current STEPS list (mutable copy will be made internally)
     * @return updates map if REPLANNING condition is met (non-empty);
     *         {@link Map#of()} if REPLANNING condition is NOT met (caller continues)
     */
    public Map<String, Object> handleReplanning(OverAllState state, List<?> existingSteps) {
        String orchStatus = state.value(OrchestrationStateKeys.ORCH_STATUS, "");

        // ===== 0. REPLANNING merge: planNode just re-planned (simplified — no level, no REPLAN_* signals) =====
        if (!OrchestrationStatus.REPLANNING.name().equals(orchStatus) || state.value(OrchestrationStateKeys.ORCH_PLAN).isEmpty()) {
            return Map.of();
        }

        Map<String, Object> updates = new LinkedHashMap<>();
        List<OrchestrationStep> newPlannedSteps = planParser.parsePlanIntoSteps(state);
        if (newPlannedSteps == null || newPlannedSteps.isEmpty()) {
            log.warn("[ReplanExecutor] REPLANNING but planNode produced no steps — aborting");
            updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.DONE.name());
            return updates;
        }

        List<Object> merged = new ArrayList<>(existingSteps);
        Map<Integer, String> origIndexToNewStepId = new LinkedHashMap<>();

        // P5: Pre-assign stepIds to ALL new steps (needed for merge + remapping)
        for (int i = 0; i < newPlannedSteps.size(); i++) {
            OrchestrationStep ps = newPlannedSteps.get(i);
            String newStepId = StepIdGenerator.nextInsertedStepId();
            ps.setStepId(newStepId);
        }

        // P5: Intent Merge — merge same-intent steps BEFORE processing
        ReplanMergeStrategy.MergeResult mergeResult = replanMergeStrategy.mergeSameIntentSteps(newPlannedSteps, merged);

        // Build origIndexToNewStepId mapping
        // For non-discarded steps: index → new stepId
        // For discarded steps: index → old stepId (so dependsOn remapping works correctly)
        for (int i = 0; i < newPlannedSteps.size(); i++) {
            OrchestrationStep ps = newPlannedSteps.get(i);
            if (mergeResult.discardedNewStepIds().contains(ps.getStepId())) {
                // Discarded — map to the old step's stepId
                String oldStepId = mergeResult.discardedNewStepIdToOldStepId().get(ps.getStepId());
                origIndexToNewStepId.put(i, oldStepId);
                log.info("[ReplanExecutor] Discarded merged new step: stepId={}, intent={} → mapped to old stepId={}",
                    ps.getStepId(), ps.getIntent(), oldStepId);
            } else {
                origIndexToNewStepId.put(i, ps.getStepId());
            }
        }

        // Add non-discarded steps to merged list
        for (int i = 0; i < newPlannedSteps.size(); i++) {
            OrchestrationStep ps = newPlannedSteps.get(i);
            if (mergeResult.discardedNewStepIds().contains(ps.getStepId())) {
                continue; // Already merged into old step, skip
            }

            ps.setIndex(merged.size());
            ps.setStatus(StepStatus.PENDING);
            // Remap dependsOnStepIds from original plan index to stepId
            String dependsOn = ps.getDependsOnStepIds();
            if (dependsOn != null && !dependsOn.isEmpty()) {
                String[] depParts = dependsOn.split("\\s*,\\s*");
                List<String> remappedParts = new ArrayList<>();
                for (String depPart : depParts) {
                    try {
                        int origDepIdx = Integer.parseInt(depPart);
                        String depStepId = origIndexToNewStepId.get(origDepIdx);
                        if (depStepId != null) {
                            remappedParts.add(depStepId);
                        } else {
                            remappedParts.add(depPart);
                        }
                    } catch (NumberFormatException e) {
                        remappedParts.add(depPart);
                    }
                }
                String remapped = String.join(",", remappedParts);
                ps.setDependsOnStepIds(remapped);
                log.info("[ReplanExecutor] Remapped dependsOnStepIds: {} → {}", dependsOn, remapped);
            }

            merged.add(ps);
            log.info("[ReplanExecutor] Merged replan step: stepId={}, index={}, domain={}, intent={}, dependsOn={}",
                ps.getStepId(), ps.getIndex(), ps.getDomain(), ps.getIntent(), ps.getDependsOnStepIds());
        }

        // Reassign indices to ensure contiguous sequence
        int idx = 0;
        for (OrchestrationStep s : StepFinder.stream(merged).toList()) {
            s.setIndex(idx++);
        }

        // P5: Prepare the first step for execution
        // If first new step was discarded (merged into old step), use the old step as firstStep
        OrchestrationStep firstStep = null;
        if (!newPlannedSteps.isEmpty()) {
            OrchestrationStep firstNewStep = newPlannedSteps.get(0);
            if (mergeResult.discardedNewStepIds().contains(firstNewStep.getStepId())) {
                // First new step was merged — find the old PENDING step
                String oldStepId = mergeResult.discardedNewStepIdToOldStepId().get(firstNewStep.getStepId());
                firstStep = StepFinder.findById(merged, oldStepId).orElse(null);
                log.info("[ReplanExecutor] First replan step was merged, using old step: stepId={}, intent={}",
                    firstStep != null ? firstStep.getStepId() : "null", firstNewStep.getIntent());
            } else {
                firstStep = firstNewStep;
            }
        }

        // Fallback: if firstStep is still null, find any PENDING step
        if (firstStep == null) {
            firstStep = StepFinder.stream(merged)
                .filter(s -> s.getStatus() == StepStatus.PENDING)
                .findFirst().orElse(null);
        }

        if (firstStep != null) {
            firstStep.setStatus(StepStatus.RUNNING);
            String sessionId = state.value(OrchestrationStateKeys.SESSION_ID, "");
            String enrichedInput = stepInputEnricher.executeEnrichmentPipeline(
                merged, firstStep, firstStep.getRewrittenInput(), state, sessionId, updates, false);

            updates.put(OrchestrationStateKeys.STEPS, merged);
            updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, firstStep.getIndex());
            updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.EXECUTING.name());
            updates.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
            updates.put("messages", List.of(new UserMessage(enrichedInput)));
            updates.put(OrchestrationStateKeys.CURRENT_ACTION, firstStep.describe());
            updates.put(OrchestrationStateKeys.STEP_STATUS, StepStatus.RUNNING.name());
            updates.put(OrchestrationStateKeys.AGENT_NAME, firstStep.getDomain().toLowerCase() + "_agent");
            updates.put(OrchestrationStateKeys.AGENT_PHASE, "REASONING");

            log.info("[ReplanExecutor] REPLANNING prepared first step: stepId={}, index={}, domain={}, intent={}",
                firstStep.getStepId(), firstStep.getIndex(), firstStep.getDomain(), firstStep.getIntent());
        } else {
            log.warn("[ReplanExecutor] REPLANNING but no step to execute — aborting");
            updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.DONE.name());
        }

        return updates;
    }
}
