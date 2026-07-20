package com.mobileagent.app.orchestration;

import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Single entry point for all orchestration state key writes.
 *
 * <p>Ensures consistent key usage, enum enforcement for ORCH_STATUS,
 * and provides a clear audit trail of which keys are written where.
 *
 * <p>Dev-profile caller logging: when system property {@code orch.state.dev} is set,
 * each write logs the caller class name for audit. This helps identify writes that
 * bypass the facade (direct {@code put(OrchestrationStateKeys.*)} calls).
 *
 * <p>Usage: callers pass their target Map (node-return updates, tool extraState,
 * graph inputs, resumeData — all are {@code Map<String, Object>}):
 * <pre>{@code
 * // Node action (OrchestrationCondition, StepPreparator, etc.)
 * Map<String, Object> updates = new LinkedHashMap<>();
 * OrchestrationStateWriter.setOrchStatus(updates, OrchestrationStatus.WAITING_USER);
 * OrchestrationStateWriter.clearWaitingQuestion(updates);
 * return updates;
 *
 * // Tool context (L2GraphTool, AskUserTool)
 * Map<String, Object> extraState = ToolContextHelper.getStateForUpdate(toolContext);
 * OrchestrationStateWriter.setWaitingQuestion(extraState, question);
 * }</pre>
 *
 * <p>The facade does NOT own the {@code updateState()} call — the caller retains
 * framework interaction. This supports both write paths (node-return and tool extraState)
 * which the framework merges differently.
 */
@Slf4j
public final class OrchestrationStateWriter {

    private static final boolean DEV_MODE = Boolean.getBoolean("orch.state.dev");

    private OrchestrationStateWriter() {}

    /** Log caller for dev-profile audit. */
    private static void audit(String key, Object value) {
        if (DEV_MODE) {
            StackWalker.StackFrame caller = StackWalker.getInstance()
                .walk(frames -> frames.skip(1).findFirst().orElse(null));
            if (caller != null) {
                log.debug("[StateWriter] {} = {} — caller: {}.{}:{}",
                    key, value != null ? (value.toString().length() > 80 ? value.toString().substring(0, 80) + "..." : value) : "null",
                    caller.getClassName(), caller.getMethodName(), caller.getLineNumber());
            }
        }
    }

    // ==================== ORCH_STATUS (enum-enforced) ====================

    public static void setOrchStatus(Map<String, Object> target, OrchestrationStatus status) {
        target.put(OrchestrationStateKeys.ORCH_STATUS, status.name());
        audit(OrchestrationStateKeys.ORCH_STATUS, status.name());
    }

    // ==================== Waiting question ====================

    public static void setWaitingQuestion(Map<String, Object> target, String question) {
        target.put(OrchestrationStateKeys.WAITING_QUESTION, question != null ? question : "");
        audit(OrchestrationStateKeys.WAITING_QUESTION, question);
    }

    public static void clearWaitingQuestion(Map<String, Object> target) {
        target.put(OrchestrationStateKeys.WAITING_QUESTION, "");
        audit(OrchestrationStateKeys.WAITING_QUESTION, "(cleared)");
    }

    // ==================== Waiting step ID ====================

    public static void setWaitingStepId(Map<String, Object> target, String stepId) {
        target.put(OrchestrationStateKeys.WAITING_STEP_ID, stepId);
        audit(OrchestrationStateKeys.WAITING_STEP_ID, stepId);
    }

    public static void clearWaitingStepId(Map<String, Object> target) {
        target.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
        audit(OrchestrationStateKeys.WAITING_STEP_ID, "(cleared)");
    }

    // ==================== Interruption reason ====================

    public static void setInterruptionReason(Map<String, Object> target, String reason) {
        target.put(OrchestrationStateKeys.INTERRUPTION_REASON, reason);
    }

    public static void clearInterruptionReason(Map<String, Object> target) {
        target.put(OrchestrationStateKeys.INTERRUPTION_REASON, "");
    }

    // ==================== Auto-resume signals (one-shot) ====================

    public static void setAutoResume(Map<String, Object> target, String stepId, String answer) {
        target.put(OrchestrationStateKeys.AUTO_RESUME_STEP_ID, stepId);
        target.put(OrchestrationStateKeys.AUTO_RESUME_ANSWER, answer);
    }

    public static void clearAutoResume(Map<String, Object> target) {
        target.put(OrchestrationStateKeys.AUTO_RESUME_STEP_ID, "");
        target.put(OrchestrationStateKeys.AUTO_RESUME_ANSWER, "");
    }

    // ==================== L2 thread binding (map operations) ====================

    @SuppressWarnings("unchecked")
    public static void bindL2Thread(Map<String, Object> target, String stepId,
                                     String l2ThreadId, Object existingMap) {
        Map<String, String> map = ensureMutableMap(existingMap);
        map.put(stepId, l2ThreadId);
        target.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, map);
    }

    @SuppressWarnings("unchecked")
    public static void unbindL2Thread(Map<String, Object> target, String stepId,
                                       Object existingMap) {
        Map<String, String> map = ensureMutableMap(existingMap);
        map.remove(stepId);
        target.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, map);
    }

    @SuppressWarnings("unchecked")
    public static void cleanCancelledL2Threads(Map<String, Object> target,
                                                 List<String> cancelledStepIds, Object existingMap) {
        Map<String, String> map = ensureMutableMap(existingMap);
        map.keySet().removeAll(cancelledStepIds);
        target.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, map);
    }

    // ==================== Step display content / summaries ====================

    public static void setStepDisplayContent(Map<String, Object> target, String content) {
        target.put(OrchestrationStateKeys.STEP_DISPLAY_CONTENT, content != null ? content : "");
    }

    @SuppressWarnings("unchecked")
    public static void putStepSummary(Map<String, Object> target, String stepId,
                                       String summary, Object existingMap) {
        Map<String, String> map = ensureMutableMap(existingMap);
        map.put(stepId, summary);
        target.put(OrchestrationStateKeys.STEP_SUMMARIES, map);
    }

    // ==================== Cancelled L1 intents ====================

    public static void setCancelledL1Intents(Map<String, Object> target, List<Map<String, String>> intents) {
        target.put(OrchestrationStateKeys.CANCELLED_L1_INTENTS, intents);
    }

    public static void clearCancelledL1Intents(Map<String, Object> target) {
        target.put(OrchestrationStateKeys.CANCELLED_L1_INTENTS, List.of());
    }

    // ==================== Observability (bulk) ====================

    public static void setObservability(Map<String, Object> target, String action,
                                         String stepStatus, String agentName, String phase) {
        target.put(OrchestrationStateKeys.CURRENT_ACTION, action);
        target.put(OrchestrationStateKeys.STEP_STATUS, stepStatus);
        target.put(OrchestrationStateKeys.AGENT_NAME, agentName);
        target.put(OrchestrationStateKeys.AGENT_PHASE, phase);
    }

    public static void setNextAction(Map<String, Object> target, String nextAction) {
        target.put(OrchestrationStateKeys.NEXT_ACTION, nextAction);
    }

    // ==================== Core step data ====================

    public static void setSteps(Map<String, Object> target, List<?> steps) {
        target.put(OrchestrationStateKeys.STEPS, steps);
    }

    public static void setCurrentStepIndex(Map<String, Object> target, int index) {
        target.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, index);
    }

    public static void setStepResults(Map<String, Object> target, Map<String, Object> results) {
        target.put(OrchestrationStateKeys.STEP_RESULTS, results);
    }

    public static void setLatestUserInput(Map<String, Object> target, String input) {
        target.put(OrchestrationStateKeys.LATEST_USER_INPUT, input);
    }

    public static void setOriginalRequest(Map<String, Object> target, String request) {
        target.put(OrchestrationStateKeys.ORIGINAL_REQUEST, request);
    }

    public static void setSessionId(Map<String, Object> target, String sessionId) {
        target.put(OrchestrationStateKeys.SESSION_ID, sessionId);
    }

    public static void setGraphThreadId(Map<String, Object> target, String threadId) {
        target.put(OrchestrationStateKeys.GRAPH_THREAD_ID, threadId);
    }

    // ==================== Helper ====================

    @SuppressWarnings("unchecked")
    private static Map<String, String> ensureMutableMap(Object existing) {
        if (existing instanceof Map) {
            return new LinkedHashMap<>((Map<String, String>) existing);
        }
        return new LinkedHashMap<>();
    }
}
