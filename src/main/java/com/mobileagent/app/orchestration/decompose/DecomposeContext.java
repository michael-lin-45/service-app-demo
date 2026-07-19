package com.mobileagent.app.orchestration.decompose;

import com.mobileagent.app.orchestration.model.OrchestrationStep;
import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Data holder for cross-Pass state during decompose operation application.
 *
 * <p>Contains immutable inputs (set via constructor) and mutable accumulated state
 * that strategies modify during the 2-Pass execution.
 */
@Data
public class DecomposeContext {

    // ==================== Immutable inputs (set via constructor) ====================

    /** Mutable list of OrchestrationStep objects */
    private final List<Object> stepsMutable;

    /** Current step index (INTERRUPTED step) */
    private final int currentIdx;

    /** The currently interrupted step (may be null) */
    private final OrchestrationStep interruptedStep;

    /** Current waiting question */
    private final String waitingQuestion;

    /** L2_STEP_THREAD_MAP — stepId → threadId */
    private final Map<String, String> existingStepThreadMap;

    /** The user's raw input */
    private final String userInput;

    // ==================== Mutable accumulated state ====================

    /** Built by INSERT, used by ANSWER/MERGE/CONDITION for resolveDependsOnStepId */
    private Map<String, String> insertedIntentToStepId = new LinkedHashMap<>();

    /** Collected by INSERT in Pass 1, consumed after Pass 1 for step creation */
    private List<com.mobileagent.app.orchestration.model.DecomposeOperation> insertOps = new ArrayList<>();

    /** Set by ANSWER order<=1 */
    private boolean hasImmediateAnswer;

    /** Set by ANSWER order<=1 */
    private String answerContent;

    /** Set during INSERT step creation */
    private int firstInsertIndex = -1;

    /** Set during INSERT step creation */
    private String lastInsertedStepIdForAutoResume;

    /**
     * Constructor with only the immutable fields.
     */
    public DecomposeContext(List<Object> stepsMutable,
                             int currentIdx,
                             OrchestrationStep interruptedStep,
                             String waitingQuestion,
                             Map<String, String> existingStepThreadMap,
                             String userInput) {
        this.stepsMutable = stepsMutable;
        this.currentIdx = currentIdx;
        this.interruptedStep = interruptedStep;
        this.waitingQuestion = waitingQuestion;
        this.existingStepThreadMap = existingStepThreadMap;
        this.userInput = userInput;
    }

    // ==================== Convenience method ====================

    /**
     * Resolve dependsOnIntent to a concrete stepId.
     * Supports comma-separated intents (e.g., "BILL_QUERY,WEALTH_FILTER") →
     * comma-separated stepIds (e.g., "s-0,s-1").
     *
     * <p>Checks newly inserted steps first, then existing steps with matching intent.
     */
    public String resolveDependsOnStepId(String dependsOnIntent) {
        if (dependsOnIntent == null || dependsOnIntent.isEmpty()) return null;

        // Single intent — fast path
        if (!dependsOnIntent.contains(",")) {
            return resolveSingleDependsOnIntent(dependsOnIntent);
        }

        // Comma-separated intents — resolve each and join
        String[] intents = dependsOnIntent.split("\\s*,\\s*");
        List<String> resolvedStepIds = new ArrayList<>();
        for (String intent : intents) {
            if (intent.isEmpty()) continue;
            String stepId = resolveSingleDependsOnIntent(intent);
            if (stepId != null) {
                resolvedStepIds.add(stepId);
            }
        }
        return resolvedStepIds.isEmpty() ? null : String.join(",", resolvedStepIds);
    }

    /**
     * Resolve a single intent to its stepId.
     * Checks insertedIntentToStepId first, then scans stepsMutable for matching intent.
     */
    private String resolveSingleDependsOnIntent(String intent) {
        // Check newly inserted steps first
        String stepId = insertedIntentToStepId.get(intent);
        if (stepId != null) return stepId;

        // Check existing steps
        for (Object o : stepsMutable) {
            if (o instanceof OrchestrationStep s) {
                if (intent.equals(s.getIntent())) {
                    return s.getStepId();
                }
            }
        }
        return null;
    }
}
