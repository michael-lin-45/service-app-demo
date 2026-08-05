package com.mobileagent.app.orchestration.node;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.orchestration.node.condition.ConditionEvaluator;
import com.mobileagent.app.orchestration.listener.StepLifecycleManager;
import com.mobileagent.app.orchestration.model.ConditionalAnswer;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Condition check node — evaluates step conditions and determines next routing.
 *
 * <p>Step lifecycle management (INTERRUPTED/COMPLETED/CANCELLED marking, STEP_RESULTS
 * writing, Memory agent_summary persistence, SSE lifecycle event emission) is delegated
 * to {@link StepLifecycleManager}. This class stays focused on condition evaluation
 * and routing decisions.
 *
 * <h3>职责</h3>
 * <ul>
 *   <li>委托 {@link StepLifecycleManager} 处理步骤生命周期（INTERRUPTED/COMPLETED/CANCELLED）</li>
 *   <li>委托 {@link ConditionEvaluator} 评估条件性回答</li>
 *   <li>委托 {@link StepRouter} 推进下一步</li>
 *   <li>本类仅保留 checkAndRoute 编排流程 + evaluateConditionalAnswers 协调逻辑</li>
 * </ul>
 */
@Slf4j
@Component
public class OrchestrationCondition {

    /** Step lifecycle management — INTERRUPTED/COMPLETED/CANCELLED, STEP_RESULTS, SSE events */
    private final StepLifecycleManager stepLifecycleManager;
    /** Condition evaluation logic — extracted from this God Class */
    private final ConditionEvaluator conditionEvaluator;
    /** Step routing/finding logic — extracted from this God Class */
    private final StepRouter stepRouter;

    public OrchestrationCondition(StepLifecycleManager stepLifecycleManager,
                                   ConditionEvaluator conditionEvaluator,
                                   StepRouter stepRouter) {
        this.stepLifecycleManager = stepLifecycleManager;
        this.conditionEvaluator = conditionEvaluator;
        this.stepRouter = stepRouter;
    }

    /**
     * Check conditions and determine next route.
     *
     * <p>执行顺序（时序关键）：
     * <ol>
     *   <li>标记步骤 COMPLETED/INTERRUPTED（委托 StepLifecycleManager）</li>
     *   <li>写 STEP_RESULTS + Memory（委托 StepLifecycleManager）</li>
     *   <li>★ 发射 SSE 事件（委托 StepLifecycleManager，此时 CURRENT_STEP_INDEX 尚未推进，时序正确）</li>
     *   <li>评估条件 + 路由决策 + 推进 CURRENT_STEP_INDEX</li>
     * </ol>
     *
     * <p>Note: CANCEL/CANCEL_ALL is handled by decomposeByIntent in OrchestrationAgent.
     */
    public Map<String, Object> checkAndRoute(OverAllState state) {
        Map<String, Object> updates = new LinkedHashMap<>();

        // Clear one-shot signals from previous cycle
        updates.put(OrchestrationStateKeys.AUTO_RESUME_STEP_ID, "");
        updates.put(OrchestrationStateKeys.AUTO_RESUME_ANSWER, "");

        int currentIdx = (int) state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
        @SuppressWarnings("unchecked")
        List<Object> stepsRaw = (List<Object>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
        String threadId = (String) state.value(OrchestrationStateKeys.GRAPH_THREAD_ID).orElse("");

        // ── 1. 检查 L2 子图 interrupt → 标记 INTERRUPTED ──
        if (stepLifecycleManager.handleL2Interrupt(state, stepsRaw, currentIdx, threadId, updates)) {
            return updates;
        }

        // ── 2. 标记当前步骤 COMPLETED 或 CANCELLED + 发射 SSE ──
        OrchestrationStep currentStep = StepFinder.findAtIndex(stepsRaw, currentIdx).orElse(null);
        stepLifecycleManager.markStepCompleted(state, currentStep, threadId, updates);

        // ── 3. 条件评估 + 路由决策 ──
        Map<String, Object> stepResults = conditionEvaluator.collectStepResults(state, updates);
        if (evaluateConditionalAnswers(stepsRaw, currentStep, stepResults, updates)) {
            return updates;
        }

        // ── 4. 推进下一步 ──
        stepRouter.advanceToNextStep(stepsRaw, currentStep, stepResults, threadId, updates);
        return updates;
    }

    /**
     * 评估条件性回答 — 若找到满足条件的 INTERRUPTED 步骤，设置 AUTO_RESUME 并返回 true（短路）。
     * 若条件不满足且 cancelIfNotMet=true，标记 CANCELLED 并返回 true（短路）。
     * 否则返回 false，继续推进下一步。
     */
    private boolean evaluateConditionalAnswers(List<Object> stepsRaw,
                                                OrchestrationStep currentStep,
                                                Map<String, Object> stepResults,
                                                Map<String, Object> updates) {
        if (currentStep == null) return false;

        // 3.1 Collect step results for condition evaluation
        log.info("[OrchestrationCondition] stepResults available: keys={}", stepResults.keySet());

        // 3.2 Collapse pure condition-evaluation steps
        conditionEvaluator.collapseRedundantConditionSteps(stepsRaw, stepResults);

        // 3.3 Phase 2D: Check conditional answers
        OrchestrationStep conditionalStep = conditionEvaluator.findConditionalAnswerTarget(stepsRaw, currentStep.getStepId(), stepResults);
        if (conditionalStep == null) return false;

        if (conditionalStep.getStatus() == StepStatus.CANCELLED) {
            log.info("[OrchestrationCondition] Conditional cancel: stepId={} cancelled (condition not met)",
                conditionalStep.getStepId());
            // 短路返回：不执行 advanceToNextStep，下一轮 checkAndRoute 会重新走到 advanceToNextStep
            updates.put(OrchestrationStateKeys.STEPS, stepsRaw);
            return true;
        }

        ConditionalAnswer ca = conditionalStep.getConditionalAnswer();
        log.info("[OrchestrationCondition] Conditional answer met for stepId={}, condition={}, answerIfMet={}",
            conditionalStep.getStepId(), ca.getCondition(), ca.getAnswerIfMet());
        updates.put(OrchestrationStateKeys.AUTO_RESUME_STEP_ID, conditionalStep.getStepId());
        updates.put(OrchestrationStateKeys.AUTO_RESUME_ANSWER, ca.getAnswerIfMet());
        updates.put(OrchestrationStateKeys.LATEST_USER_INPUT, ca.getAnswerIfMet());
        updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, conditionalStep.getIndex());
        updates.put(OrchestrationStateKeys.WAITING_QUESTION, "");
        updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.EXECUTING.name());
        conditionalStep.setConditionalAnswer(null);
        conditionalStep.setStatus(StepStatus.RUNNING);
        updates.put(OrchestrationStateKeys.STEPS, stepsRaw);
        return true;
    }
}
