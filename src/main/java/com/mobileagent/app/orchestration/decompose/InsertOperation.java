package com.mobileagent.app.orchestration.decompose;

import com.mobileagent.app.orchestration.model.DecomposeOperation;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Strategy for INSERT operations (Pass 1).
 *
 * <p>Checks if op.getIntent() already exists as INTERRUPTED or PENDING step:
 * <ul>
 *   <li>If matches INTERRUPTED step → convert op.setType("ANSWER") (so Pass 2 picks it up)</li>
 *   <li>If matches PENDING step → convert op.setType("MERGE") (so Pass 2 picks it up)</li>
 *   <li>If not converted → add op to context.getInsertOps()</li>
 * </ul>
 *
 * <p>NOTE: The INSERT→ANSWER/MERGE conversion modifies op.type, which affects how Pass 2
 * processes it. This is intentional and must be preserved.
 */
@Slf4j
@Component
public class InsertOperation implements DecomposeOperationStrategy {

    @Override
    public String type() {
        return "INSERT";
    }

    @Override
    public int pass() {
        return 1;
    }

    @Override
    public void apply(DecomposeOperation op, DecomposeContext context) {
        // Check if intent already exists as INTERRUPTED or PENDING step
        // If so, convert to ANSWER (INTERRUPTED) or MERGE (PENDING) instead of creating duplicate
        String existingIntent = op.getIntent();
        boolean converted = false;
        if (existingIntent != null) {
            for (Object o : context.getStepsMutable()) {
                if (o instanceof OrchestrationStep s) {
                    if (existingIntent.equals(s.getIntent())) {
                        if (s.getStatus() == StepStatus.INTERRUPTED && context.getInterruptedStep() != null
                                && s.getStepId().equals(context.getInterruptedStep().getStepId())) {
                            // Same intent as interrupted step → convert to ANSWER
                            op.setType("ANSWER");
                            converted = true;
                            log.info("[OrchestrationAgent.applyDecomposeOperations] INSERT→ANSWER conversion: intent={} matches interrupted step",
                                existingIntent);
                            break;
                        } else if (s.getStatus() == StepStatus.PENDING) {
                            // Same intent as PENDING step → convert to MERGE
                            op.setType("MERGE");
                            converted = true;
                            log.info("[OrchestrationAgent.applyDecomposeOperations] INSERT→MERGE conversion: intent={} matches pending step",
                                existingIntent);
                            break;
                        }
                    }
                }
            }
        }
        if (!converted) {
            context.getInsertOps().add(op);
        }
    }
}
