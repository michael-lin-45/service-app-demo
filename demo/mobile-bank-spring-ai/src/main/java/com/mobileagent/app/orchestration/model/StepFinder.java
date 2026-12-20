package com.mobileagent.app.orchestration.model;

import lombok.extern.slf4j.Slf4j;

import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Utility for finding and filtering OrchestrationStep instances from List<Object>.
 * Centralizes all instanceof checks so they exist in exactly one place.
 */
@Slf4j
public final class StepFinder {

    private StepFinder() {}

    /**
     * Stream all OrchestrationStep instances from a List<Object>,
     * silently skipping non-OrchestrationStep entries.
     */
    public static Stream<OrchestrationStep> stream(List<Object> steps) {
        if (steps == null) return Stream.empty();
        return steps.stream()
            .filter(obj -> {
                if (obj instanceof OrchestrationStep) return true;
                if (obj != null) {
                    log.debug("[StepFinder] Skipping non-OrchestrationStep entry: {}", obj.getClass().getSimpleName());
                }
                return false;
            })
            .map(obj -> (OrchestrationStep) obj);
    }

    /**
     * Find first step matching stepId.
     */
    public static Optional<OrchestrationStep> findById(List<Object> steps, String stepId) {
        if (stepId == null) return Optional.empty();
        return stream(steps)
            .filter(s -> stepId.equals(s.getStepId()))
            .findFirst();
    }

    /**
     * Find first step matching intent.
     */
    public static Optional<OrchestrationStep> findByIntent(List<Object> steps, String intent) {
        if (intent == null) return Optional.empty();
        return stream(steps)
            .filter(s -> intent.equals(s.getIntent()))
            .findFirst();
    }

    /**
     * Get step at index, returning empty if index is out of bounds or entry is not OrchestrationStep.
     */
    public static Optional<OrchestrationStep> findAtIndex(List<Object> steps, int index) {
        if (steps == null || index < 0 || index >= steps.size()) return Optional.empty();
        Object obj = steps.get(index);
        if (obj instanceof OrchestrationStep s) return Optional.of(s);
        log.debug("[StepFinder] Non-OrchestrationStep at index {}: {}", index, obj != null ? obj.getClass().getSimpleName() : "null");
        return Optional.empty();
    }

    /**
     * Filter steps by status.
     */
    public static List<OrchestrationStep> filterByStatus(List<Object> steps, StepStatus status) {
        if (status == null) return List.of();
        return stream(steps)
            .filter(s -> s.getStatus() == status)
            .collect(Collectors.toList());
    }

    /**
     * Check if all dependencies of a step are resolved (COMPLETED, SKIPPED, or CANCELLED).
     * Returns true if dependsOnStepIds is null or empty (no dependencies = all met).
     *
     * <p>This is the single canonical dependency-resolution check used by both
     * {@code StepRouter.findNextPendingStep} (routing past unresolved dependencies)
     * and {@code ConditionEvaluator.findConditionalAnswerTarget} (guarding condition
     * evaluation until all depended-on steps are resolved). Previously these two
     * call sites maintained near-identical private copies
     * ({@code StepRouter.isDependencyMet} and
     * {@code ConditionEvaluator.areAllDependenciesMet}) kept in sync by hand via
     * Javadoc cross-references — now unified here.
     *
     * <p>Resolved statuses: COMPLETED, SKIPPED, CANCELLED.
     * <ul>
     *   <li>COMPLETED — step executed successfully, result data available</li>
     *   <li>SKIPPED — condition not met, step bypassed</li>
     *   <li>CANCELLED — user cancelled, no result data but dependency is "resolved"
     *       (condition evaluation on a CANCELLED dependency returns NOT_EVALUABLE,
     *       clearing conditionalAnswer so popTopInterrupted can recover the step —
     *       preventing deadlock)</li>
     * </ul>
     *
     * @param dependsOnStepIds comma-separated dependency step IDs (e.g., "s-0,s-1")
     * @param steps raw step list from state
     * @return true if all dependencies are resolved (or there are none)
     */
    public static boolean areDependenciesResolved(String dependsOnStepIds, List<Object> steps) {
        if (dependsOnStepIds == null || dependsOnStepIds.isEmpty()) {
            return true;
        }
        for (String depId : dependsOnStepIds.split("\\s*,\\s*")) {
            if (depId.isEmpty()) continue;
            OrchestrationStep depStep = findById(steps, depId.trim()).orElse(null);
            if (depStep == null
                    || (depStep.getStatus() != StepStatus.COMPLETED
                        && depStep.getStatus() != StepStatus.SKIPPED
                        && depStep.getStatus() != StepStatus.CANCELLED)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Safe cast of a single object to OrchestrationStep.
     * Returns null and logs a warning if the object is not an OrchestrationStep.
     * Prefer findById/findAtIndex over cast when possible.
     */
    public static OrchestrationStep cast(Object obj) {
        if (obj instanceof OrchestrationStep s) return s;
        if (obj != null) {
            log.warn("[StepFinder] Unexpected type: {} — expected OrchestrationStep", obj.getClass().getSimpleName());
        }
        return null;
    }
}
