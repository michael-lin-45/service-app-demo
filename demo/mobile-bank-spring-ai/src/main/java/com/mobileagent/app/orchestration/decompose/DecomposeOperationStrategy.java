package com.mobileagent.app.orchestration.decompose;

import com.mobileagent.app.orchestration.model.DecomposeOperation;

/**
 * Strategy for applying a single decompose operation.
 * All operation types implement this interface: INSERT, ANSWER, MERGE, CONDITION, CANCEL, CANCEL_ALL.
 * DecomposeOperationExecutor resolves strategies via type-based lookup — no inline operation handling.
 *
 * @see DecomposeOperationExecutor
 */
public interface DecomposeOperationStrategy {
    /** Operation type this strategy handles (e.g., "INSERT", "ANSWER") */
    String type();
    
    /** Which pass this strategy runs in: 1 (structural) or 2 (content) */
    int pass();
    
    /** Apply the operation, modifying context state */
    void apply(DecomposeOperation op, DecomposeContext context);
}
