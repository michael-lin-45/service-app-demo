package com.mobileagent.app.orchestration.model;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Unified stepId generator for dynamically inserted steps.
 *
 * <p>Produces deterministic, collision-free IDs: {@code "s-ins-{counter}"}.
 * Counter is JVM-scoped (resets on restart), which is safe because stepIds
 * are only compared within a single orchestration session's step list —
 * cross-session counter values never collide within a session (they're
 * globally unique, which is strictly stronger than session-unique).
 *
 * <p>Initial plan steps use {@code "s-{index}"} format (assigned by
 * {@link com.mobileagent.app.orchestration.node.PlanParser}) — this generator
 * is only for steps inserted at runtime (decompose operations, replanning).
 *
 * <h3>Why not {@code System.nanoTime()}</h3>
 * <p>The old pattern {@code "s-ins-" + Integer.toHexString(System.nanoTime() & 0xFFFFFF)}
 * has two problems:
 * <ol>
 *   <li>Non-deterministic: same plan re-generated gets different stepIds</li>
 *   <li>Collision risk: two calls within the same nanosecond resolution produce the same hex</li>
 * </ol>
 * AtomicInteger counter is deterministic and collision-free.
 */
public class StepIdGenerator {

    private static final AtomicInteger COUNTER = new AtomicInteger(0);

    /**
     * Generate a unique stepId for a dynamically inserted step.
     * Format: "s-ins-{counter}" (e.g., "s-ins-0", "s-ins-1", "s-ins-2")
     *
     * @return unique stepId string
     */
    public static String nextInsertedStepId() {
        return "s-ins-" + COUNTER.getAndIncrement();
    }

    /**
     * Reset the counter (for testing only — ensures deterministic stepIds across test runs).
     */
    public static void reset() {
        COUNTER.set(0);
    }

    private StepIdGenerator() {}
}
