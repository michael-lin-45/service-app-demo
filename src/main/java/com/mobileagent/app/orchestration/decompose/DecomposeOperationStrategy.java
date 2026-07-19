package com.mobileagent.app.orchestration.decompose;

import com.mobileagent.app.orchestration.model.DecomposeOperation;

/**
 * Strategy for applying a single decompose operation.
 * Complex operations (INSERT, ANSWER, MERGE, CONDITION) implement this interface.
 * Simple operations (CANCEL, CANCEL_ALL) are handled directly by DecomposeOperationExecutor.
 */
public interface DecomposeOperationStrategy {
    /** Operation type this strategy handles (e.g., "INSERT", "ANSWER") */
    String type();
    
    /** Which pass this strategy runs in: 1 (structural) or 2 (content) */
    int pass();
    
    /** Apply the operation, modifying context state */
    void apply(DecomposeOperation op, DecomposeContext context);
}
