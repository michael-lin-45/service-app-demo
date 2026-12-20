package com.mobileagent.app.orchestration.model;

import com.alibaba.cloud.ai.graph.OverAllState;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * StepResumeBindingHelper — L2_STEP_RESUME_BINDING: stepId → (toolName + threadId).
 *
 * <p>The value is {@code toolName + SEPARATOR + threadId}. The owner is only trusted when
 * the recorded threadId equals the resolved threadId; otherwise the entry is treated as
 * unknown identity (stale or adopted thread), never as a mismatch. ReplaceStrategy requires
 * every mutation to write the complete map back.
 */
public final class StepResumeBindingHelper {

    private static final char SEPARATOR = '\u0001';

    private StepResumeBindingHelper() {}

    public static Map<String, String> get(Map<String, Object> source) {
        if (source == null) return new LinkedHashMap<>();
        return copyToStringMap(source.get(OrchestrationStateKeys.L2_STEP_RESUME_BINDING));
    }

    public static Map<String, String> get(OverAllState state) {
        if (state == null) return new LinkedHashMap<>();
        return copyToStringMap(state.value(OrchestrationStateKeys.L2_STEP_RESUME_BINDING).orElse(null));
    }

    /** Updates map first, committed state as fallback — same rule as StepThreadMapHelper. */
    public static Map<String, String> get(Map<String, Object> updates, OverAllState state) {
        if (updates != null && updates.containsKey(OrchestrationStateKeys.L2_STEP_RESUME_BINDING)) {
            return get(updates);
        }
        return get(state);
    }

    public static void put(Map<String, Object> target, Map<String, String> source,
                           String stepId, String toolName, String threadId) {
        if (stepId == null || stepId.isEmpty() || toolName == null || threadId == null) return;
        Map<String, String> copy = new LinkedHashMap<>(source);
        copy.put(stepId, toolName + SEPARATOR + threadId);
        target.put(OrchestrationStateKeys.L2_STEP_RESUME_BINDING, copy);
    }

    public static boolean remove(Map<String, Object> target, Map<String, String> source, String stepId) {
        if (stepId == null || stepId.isEmpty() || !source.containsKey(stepId)) return false;
        Map<String, String> copy = new LinkedHashMap<>(source);
        copy.remove(stepId);
        target.put(OrchestrationStateKeys.L2_STEP_RESUME_BINDING, copy);
        return true;
    }

    public static boolean removeAll(Map<String, Object> target, Map<String, String> source, Set<String> stepIds) {
        if (stepIds == null || stepIds.isEmpty()) return false;
        Map<String, String> copy = new LinkedHashMap<>(source);
        boolean anyRemoved = copy.keySet().removeAll(stepIds);
        if (anyRemoved) {
            target.put(OrchestrationStateKeys.L2_STEP_RESUME_BINDING, copy);
        }
        return anyRemoved;
    }

    /**
     * Owner recorded for this step, or null when absent or bound to a different threadId.
     * A mismatch here would be unsafe to trust: adopted threads and orphaned entries are
     * indistinguishable, so identity stays unknown and checkpoint existence decides.
     */
    public static String ownerOf(Map<String, String> bindings, String stepId, String resolvedThreadId) {
        if (bindings == null || stepId == null || resolvedThreadId == null) return null;
        return ownerOf(bindings.get(stepId), resolvedThreadId);
    }

    /** Owner from a single raw binding, or null when absent or bound to a different threadId. */
    public static String ownerOf(String binding, String resolvedThreadId) {
        if (binding == null || resolvedThreadId == null) return null;
        int idx = binding.indexOf(SEPARATOR);
        if (idx <= 0) return null;
        String owner = binding.substring(0, idx);
        String boundThreadId = binding.substring(idx + 1);
        return resolvedThreadId.equals(boundThreadId) ? owner : null;
    }

    private static Map<String, String> copyToStringMap(Object raw) {
        if (raw instanceof Map<?, ?> map) {
            Map<String, String> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                result.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
            }
            return result;
        }
        return new LinkedHashMap<>();
    }
}
