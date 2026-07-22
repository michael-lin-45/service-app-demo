package com.mobileagent.app.orchestration.decompose;

import com.mobileagent.app.orchestration.model.DecomposeOperation;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Strategy for CANCEL operations (Pass 1).
 *
 * <p>Cancel a specific step by op.getIntent().
 * If no intent specified → cancel the interrupted step.
 *
 * <p>Cancel logic:
 * <ul>
 *   <li>Has l2ThreadId in existingStepThreadMap → cancelSignal=true, keep status (L2GraphTool will cancel cleanly)</li>
 *   <li>No l2ThreadId → CANCELLED directly, will be skipped</li>
 * </ul>
 *
 * <p>After cancelling, removes downstream dependsOn references to the cancelled step,
 * so downstream steps are not blocked by the cancelled step.
 */
@Slf4j
@Component
public class CancelOperation implements DecomposeOperationStrategy {

    @Override
    public String type() {
        return "CANCEL";
    }

    @Override
    public int pass() {
        return 1;
    }

    @Override
    public void apply(DecomposeOperation op, DecomposeContext context) {
        OrchestrationStep interruptedStep = context.getInterruptedStep();

        if (op.getIntent() != null) {
            // Find the step matching op.getIntent()
            OrchestrationStep cancelTarget = StepFinder.stream(context.getStepsMutable())
                .filter(s -> op.getIntent().equals(s.getIntent())
                    && s.getStatus() != StepStatus.COMPLETED
                    && s.getStatus() != StepStatus.SKIPPED
                    && s.getStatus() != StepStatus.CANCELLED)
                .findFirst().orElse(null);
            if (cancelTarget != null) {
                applyCancelToStep(cancelTarget, context.getExistingStepThreadMap(), "CancelOperation");
                removeDownstreamDependsOn(context.getStepsMutable(), cancelTarget.getStepId());
            } else {
                log.warn("[CancelOperation] No active step found for intent={}", op.getIntent());
            }
        } else if (interruptedStep != null) {
            // No intent specified — cancel the interrupted step (backward compatible)
            applyCancelToStep(interruptedStep, context.getExistingStepThreadMap(), "CancelOperation");
            removeDownstreamDependsOn(context.getStepsMutable(), interruptedStep.getStepId());
        }
    }

    /**
     * Cancel a single step: set cancelSignal (L2 active) or CANCELLED (no L2).
     *
     * <p>Shared between CancelOperation (single-step cancel) and CancelAllOperation
     * (cancel all steps). The {@code logTag} parameter preserves per-caller log tags.
     *
     * <p>l2ThreadId resolution order:
     * <ol>
     *   <li>existingStepThreadMap (from L2_STEP_THREAD_MAP in graph state) — most up-to-date if present</li>
     *   <li>step.getL2ThreadId() — saved by StepLifecycleManager on interrupt, always available
     *       on INTERRUPTED steps even if the map hasn't been merged yet</li>
     * </ol>
     *
     * <p>Why fallback: the graph state's L2_STEP_THREAD_MAP may not reflect the latest
     * threadId due to state merge timing (updates written by L2GraphTool are only merged
     * into state after the node completes). But the step object's l2ThreadId field is set
     * synchronously by StepLifecycleManager on interrupt, so it's always reliable.
     *
     * @param step the step to cancel
     * @param existingStepThreadMap stepId → threadId map from graph state
     * @param logTag log tag for per-caller identification (e.g., "CancelOperation", "CancelAllOperation")
     */
    static void applyCancelToStep(OrchestrationStep step, Map<String, String> existingStepThreadMap, String logTag) {
        // Dual-source resolution: map first, then step's own field
        String threadId = existingStepThreadMap.get(step.getStepId());
        if ((threadId == null || threadId.isEmpty()) && step.getL2ThreadId() != null && !step.getL2ThreadId().isEmpty()) {
            threadId = step.getL2ThreadId();
            log.debug("[{}] l2ThreadId not in stepThreadMap, using step's own l2ThreadId: stepId={}, threadId={}",
                logTag, step.getStepId(), threadId);
        }

        if (threadId != null && !threadId.isEmpty()) {
            // L2 subgraph active — set cancelSignal so L2GraphTool cancels it cleanly
            step.setCancelSignal(true);
            step.setRewrittenInput("用户取消该操作");
            step.setL2ThreadId(threadId);
            log.info("[{}] cancelSignal: stepId={} intent={} l2ThreadId={}",
                logTag, step.getStepId(), step.getIntent(), threadId);
        } else {
            // No L2 subgraph — mark CANCELLED directly, will be skipped
            step.setStatus(StepStatus.CANCELLED);
            step.setCancelReason("用户主动取消");
            log.info("[{}] cancelled: stepId={} intent={}",
                logTag, step.getStepId(), step.getIntent());
        }
    }

    /**
     * 清理下游步骤对被取消步骤的 dependsOn 引用。
     *
     * <p>当一个步骤被 CANCEL 时，依赖它的下游步骤不应因 dependsOn 不满足而被连带 SKIPPED。
     * 例如：s-1(TRANSFER) 被取消，s-2(WEALTH_PURCHASE) dependsOn=s-1，
     * 取消转账不应导致购买也被跳过——s-2 应该移除对 s-1 的依赖，独立执行。
     *
     * <p>只处理非 COMPLETED/SKIPPED/CANCELLED 的下游步骤（已终结的步骤不需要改）。
     *
     * @param stepsMutable 步骤列表
     * @param cancelledStepId 被取消步骤的 stepId
     */
    static void removeDownstreamDependsOn(List<Object> stepsMutable, String cancelledStepId) {
        for (OrchestrationStep s : StepFinder.stream(stepsMutable).toList()) {
            if (s.getStatus() != StepStatus.COMPLETED
                    && s.getStatus() != StepStatus.SKIPPED
                    && s.getStatus() != StepStatus.CANCELLED) {
                String dependsOn = s.getDependsOnStepIds();
                if (dependsOn != null && dependsOn.contains(cancelledStepId)) {
                    // 移除对被取消步骤的依赖引用
                    String[] deps = dependsOn.split("\\s*,\\s*");
                    List<String> remaining = new ArrayList<>();
                    for (String dep : deps) {
                        if (!dep.trim().equals(cancelledStepId)) {
                            remaining.add(dep.trim());
                        }
                    }
                    String newDependsOn = String.join(",", remaining);
                    s.setDependsOnStepIds(newDependsOn.isEmpty() ? null : newDependsOn);
                    log.info("[CancelOperation] Removed dependsOn {} from stepId={} (step cancelled), new dependsOn={}",
                        cancelledStepId, s.getStepId(), newDependsOn.isEmpty() ? "null" : newDependsOn);
                }
            }
        }
    }
}
