package com.mobileagent.app.orchestration.model;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * StepThreadMapHelper — unified read/mutate/write operations for L2_STEP_THREAD_MAP.
 *
 * <p>L2_STEP_THREAD_MAP (Map<String, String>: stepId → l2ThreadId) tracks which
 * L2 subgraph thread is running for each step, enabling resume and cancel. It is
 * registered with ReplaceStrategy in OrchestrationGraphConfig, meaning state
 * merges do FULL REPLACEMENT — any partial write loses all other entries.
 *
 * <h3>Mutability Strategy: Always Copy</h3>
 * All read methods return a mutable LinkedHashMap defensive copy with String
 * keys/values. All mutation methods copy the source map before mutating. This unifies
 * the three previous strategies (no-check, instanceof-check, always-copy) into the
 * safest one, fixing 3 latent UnsupportedOperationException bugs in L2GraphTool.
 *
 * <h3>ReplaceStrategy Invariant</h3>
 * Every mutation method writes the COMPLETE map back to the target update map. This
 * is mandatory because ReplaceStrategy replaces the entire value on merge — a partial
 * write (only the changed entry) would lose all other stepId→threadId mappings.
 *
 * <h3>Usage Pattern</h3>
 * <pre>
 * // PUT (L2GraphTool — source = extraState):
 * StepThreadMapHelper.put(extraState, StepThreadMapHelper.get(extraState), stepId, threadId);
 *
 * // PUT (StepInputEnricher — dual-source):
 * StepThreadMapHelper.put(updates, StepThreadMapHelper.get(updates, state), stepId, threadId);
 *
 * // REMOVE (StepLifecycleManager — source = state):
 * if (StepThreadMapHelper.remove(updates, StepThreadMapHelper.get(state), stepId)) {
 *     log.info("Removed stepId={}", stepId);
 * }
 *
 * // BATCH REMOVE (DecomposeOperationExecutor — pre-resolved source):
 * StepThreadMapHelper.removeAll(updateData, context.getExistingStepThreadMap(), cancelledStepIds);
 * </pre>
 */
public final class StepThreadMapHelper {

    private StepThreadMapHelper() {}

    // ===== Read (returns mutable defensive copy, never null) =====

    /**
     * Read L2_STEP_THREAD_MAP from an update map (e.g., extraState, updates).
     * Returns a mutable LinkedHashMap with String keys/values. If the key
     * is missing or the value is not a Map, returns an empty mutable LinkedHashMap.
     */
    public static Map<String, String> get(Map<String, Object> source) {
        if (source == null) return new LinkedHashMap<>();
        Object raw = source.get(OrchestrationStateKeys.L2_STEP_THREAD_MAP);
        return copyToStringMap(raw);
    }

    /**
     * Read L2_STEP_THREAD_MAP from committed graph state.
     * Returns a mutable LinkedHashMap with String keys/values. If the key
     * is missing or the value is not a Map, returns an empty mutable LinkedHashMap.
     */
    public static Map<String, String> get(OverAllState state) {
        if (state == null) return new LinkedHashMap<>();
        Object raw = state.value(OrchestrationStateKeys.L2_STEP_THREAD_MAP).orElse(null);
        return copyToStringMap(raw);
    }

    /**
     * Read L2_STEP_THREAD_MAP using dual-source resolution: update map first,
     * committed state as fallback.
     *
     * <p>This handles the case where a prior operation in the same node already
     * wrote L2_STEP_THREAD_MAP to the updates map (newer than committed state).
     */
    public static Map<String, String> get(Map<String, Object> updates, OverAllState state) {
        if (updates != null && updates.containsKey(OrchestrationStateKeys.L2_STEP_THREAD_MAP)) {
            return get(updates);
        }
        return get(state);
    }

    // ===== Mutate + Write-back =====

    /**
     * Put a stepId → threadId entry into L2_STEP_THREAD_MAP and write the complete
     * map to the target update map. ReplaceStrategy-safe: always writes the complete map.
     *
     * @param target   the update map to write the result to (e.g., extraState, updates)
     * @param source   the current stepThreadMap (pre-resolved via get()); not modified
     * @param stepId   the step ID key (no-op if null/empty)
     * @param threadId the L2 thread ID value
     */
    public static void put(Map<String, Object> target, Map<String, String> source,
                           String stepId, String threadId) {
        if (stepId == null || stepId.isEmpty()) return;
        Map<String, String> copy = new LinkedHashMap<>(source);
        copy.put(stepId, threadId);
        target.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, copy);
    }

    /**
     * Remove a single stepId entry from L2_STEP_THREAD_MAP and write the complete
     * map to the target update map. No-op safe: if stepId not present, does NOT write
     * to target (avoids ReplaceStrategy merge with stale map).
     *
     * @return true if the entry existed and was removed; false if not present (no write)
     */
    public static boolean remove(Map<String, Object> target, Map<String, String> source,
                                 String stepId) {
        if (stepId == null || stepId.isEmpty()) return false;
        if (!source.containsKey(stepId)) return false;
        Map<String, String> copy = new LinkedHashMap<>(source);
        copy.remove(stepId);
        target.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, copy);
        return true;
    }

    /**
     * Remove multiple stepId entries from L2_STEP_THREAD_MAP and write the complete
     * map to the target update map. No-op safe: if none present, does NOT write.
     *
     * @return true if at least one entry was removed; false if none present (no write)
     */
    public static boolean removeAll(Map<String, Object> target, Map<String, String> source,
                                     Set<String> stepIds) {
        if (stepIds == null || stepIds.isEmpty()) return false;
        Map<String, String> copy = new LinkedHashMap<>(source);
        boolean anyRemoved = copy.keySet().removeAll(stepIds);
        if (anyRemoved) {
            target.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, copy);
        }
        return anyRemoved;
    }

    // ===== Internal =====

    /** Defensive copy with String key/value conversion. Returns empty map for null/non-Map. */
    private static Map<String, String> copyToStringMap(Object raw) {
        if (raw instanceof Map) {
            Map<String, String> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) raw).entrySet()) {
                result.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
            }
            return result;
        }
        return new LinkedHashMap<>();
    }
}
