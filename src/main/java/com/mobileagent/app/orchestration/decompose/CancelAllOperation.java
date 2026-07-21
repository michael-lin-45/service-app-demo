package com.mobileagent.app.orchestration.decompose;

import com.mobileagent.app.orchestration.model.DecomposeOperation;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Strategy for CANCEL_ALL operations (Pass 1).
 *
 * <p>Cancel all non-COMPLETED/SKIPPED steps.
 *
 * <p>Cancel logic (same as CANCEL for individual steps):
 * <ul>
 *   <li>Has l2ThreadId in existingStepThreadMap → cancelSignal=true, keep status (L2GraphTool will cancel cleanly)</li>
 *   <li>No l2ThreadId → CANCELLED directly, will be skipped</li>
 * </ul>
 *
 * <p>Unlike CANCEL, CANCEL_ALL does not need removeDownstreamDependsOn because
 * ALL non-completed steps are cancelled — there are no downstream steps to preserve.
 */
@Slf4j
@Component
public class CancelAllOperation implements DecomposeOperationStrategy {

    @Override
    public String type() {
        return "CANCEL_ALL";
    }

    @Override
    public int pass() {
        return 1;
    }

    @Override
    public void apply(DecomposeOperation op, DecomposeContext context) {
        for (OrchestrationStep s : StepFinder.stream(context.getStepsMutable()).toList()) {
            if (s.getStatus() != StepStatus.COMPLETED
                    && s.getStatus() != StepStatus.SKIPPED
                    && s.getStatus() != StepStatus.CANCELLED) {
                // Dual-source resolution: map first, then step's own l2ThreadId field
                String threadId = context.getExistingStepThreadMap().get(s.getStepId());
                if ((threadId == null || threadId.isEmpty()) && s.getL2ThreadId() != null && !s.getL2ThreadId().isEmpty()) {
                    threadId = s.getL2ThreadId();
                    log.debug("[CancelAllOperation] l2ThreadId not in stepThreadMap, using step's own l2ThreadId: stepId={}, threadId={}",
                        s.getStepId(), threadId);
                }

                if (threadId != null && !threadId.isEmpty()) {
                    // L2 subgraph active — set cancelSignal so L2GraphTool cancels it cleanly
                    s.setCancelSignal(true);
                    s.setRewrittenInput("用户取消该操作");
                    s.setL2ThreadId(threadId);
                    // Keep status as-is (INTERRUPTED/PENDING) so L2GraphTool can pick it up
                    log.info("[CancelAllOperation] cancelSignal: stepId={} intent={} l2ThreadId={}",
                        s.getStepId(), s.getIntent(), threadId);
                } else {
                    // No L2 subgraph — mark CANCELLED directly, will be skipped
                    s.setStatus(StepStatus.CANCELLED);
                    s.setCancelReason("用户主动取消");
                    log.info("[CancelAllOperation] cancelled: stepId={} intent={}",
                        s.getStepId(), s.getIntent());
                }
            }
        }
    }
}
