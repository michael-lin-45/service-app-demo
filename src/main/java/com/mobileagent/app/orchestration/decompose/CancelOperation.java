package com.mobileagent.app.orchestration.decompose;

import com.mobileagent.app.orchestration.model.DecomposeOperation;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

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
            OrchestrationStep cancelTarget = null;
            for (Object o : context.getStepsMutable()) {
                if (o instanceof OrchestrationStep s
                        && op.getIntent().equals(s.getIntent())
                        && s.getStatus() != StepStatus.COMPLETED
                        && s.getStatus() != StepStatus.SKIPPED
                        && s.getStatus() != StepStatus.CANCELLED) {
                    cancelTarget = s;
                    break;
                }
            }
            if (cancelTarget != null) {
                cancelStep(cancelTarget, context.getExistingStepThreadMap());
                removeDownstreamDependsOn(context.getStepsMutable(), cancelTarget.getStepId());
            } else {
                log.warn("[CancelOperation] No active step found for intent={}", op.getIntent());
            }
        } else if (interruptedStep != null) {
            // No intent specified — cancel the interrupted step (backward compatible)
            cancelStep(interruptedStep, context.getExistingStepThreadMap());
            removeDownstreamDependsOn(context.getStepsMutable(), interruptedStep.getStepId());
        }
    }

    /**
     * Cancel a single step: set cancelSignal (L2 active) or CANCELLED (no L2).
     */
    private void cancelStep(OrchestrationStep step, java.util.Map<String, String> existingStepThreadMap) {
        String threadId = existingStepThreadMap.get(step.getStepId());
        if (threadId != null && !threadId.isEmpty()) {
            // L2 subgraph active — set cancelSignal so L2GraphTool cancels it cleanly
            step.setCancelSignal(true);
            step.setRewrittenInput("用户取消该操作");
            step.setL2ThreadId(threadId);
            log.info("[CancelOperation] cancelSignal: stepId={} intent={} l2ThreadId={}",
                step.getStepId(), step.getIntent(), threadId);
        } else {
            // No L2 subgraph — mark CANCELLED directly, will be skipped
            step.setStatus(StepStatus.CANCELLED);
            step.setCancelReason("用户主动取消");
            log.info("[CancelOperation] cancelled: stepId={} intent={}",
                step.getStepId(), step.getIntent());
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
        for (Object o : stepsMutable) {
            if (o instanceof OrchestrationStep s
                    && s.getStatus() != StepStatus.COMPLETED
                    && s.getStatus() != StepStatus.SKIPPED
                    && s.getStatus() != StepStatus.CANCELLED) {
                String dependsOn = s.getDependsOnStepIds();
                if (dependsOn != null && dependsOn.contains(cancelledStepId)) {
                    // 移除对被取消步骤的依赖引用
                    String[] deps = dependsOn.split("\\s*,\\s*");
                    java.util.List<String> remaining = new java.util.ArrayList<>();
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
