package com.mobileagent.app.orchestration.node;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.orchestration.ClarifyPeerDomainResolver;
import com.mobileagent.app.orchestration.node.condition.ConditionEvaluator;
import com.mobileagent.app.orchestration.listener.StepLifecycleManager;
import com.mobileagent.app.orchestration.model.ConditionalAnswer;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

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
    /** C2 fix: Config-driven clarify-peer domain check */
    private final ClarifyPeerDomainResolver clarifyPeerResolver;

    public OrchestrationCondition(StepLifecycleManager stepLifecycleManager,
                                   ConditionEvaluator conditionEvaluator,
                                   StepRouter stepRouter,
                                   ClarifyPeerDomainResolver clarifyPeerResolver) {
        this.stepLifecycleManager = stepLifecycleManager;
        this.conditionEvaluator = conditionEvaluator;
        this.stepRouter = stepRouter;
        this.clarifyPeerResolver = clarifyPeerResolver;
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
        log.info("[OrchestrationCondition] ★ conditionCheckNode invoked: currentIdx={}, stepId={}, intent={}, domain={}",
            currentIdx,
            currentStep != null ? currentStep.getStepId() : "null",
            currentStep != null ? currentStep.getIntent() : "null",
            currentStep != null ? currentStep.getDomain() : "null");
        stepLifecycleManager.markStepCompleted(state, currentStep, threadId, updates);

        // ── 3. 条件评估 + 路由决策 ──
        Map<String, Object> stepResults = conditionEvaluator.collectStepResults(state, updates);
        if (evaluateConditionalAnswers(stepsRaw, currentStep, stepResults, updates)) {
            return updates;
        }

        // ── 3.5 CLARIFY 路由 ──
        // CLARIFY 步骤完成后：
        //   clarifiedText 非空 → REPLANNING（带着澄清文本回到 planNode，ReplanExecutor 保留已有步骤）
        //     - 独立澄清（decompose 插入）：CLARIFY 解析出新意图 → re-plan 创建业务步骤
        //     - 前置澄清（已有下游步骤）：CLARIFY 结果注入下游 → re-plan 更新下游 rewrittenInput
        //   clarifiedText 为空 → recover 或 complete
        if (currentStep != null && clarifyPeerResolver.isClarifyPeer(currentStep.getDomain())) {
            Object clarifiedObj = stepResults.get(currentStep.getStepId());
            String clarifiedText = clarifiedObj != null ? clarifiedObj.toString() : "";

            // 诊断日志：打印所有步骤状态，排查 CLARIFY 路由问题
            log.info("[OrchestrationCondition] ★ CLARIFY step completed: stepId={}, stepIdx={}, clarifiedTextLen={}",
                currentStep.getStepId(), currentStep.getIndex(), clarifiedText.length());
            for (OrchestrationStep s : StepFinder.stream(stepsRaw).toList()) {
                log.info("[OrchestrationCondition]   step[{}] id={} intent={} domain={} status={} rewrittenInput={}",
                    s.getIndex(), s.getStepId(), s.getIntent(), s.getDomain(), s.getStatus(),
                    s.getRewrittenInput() != null && s.getRewrittenInput().length() > 60
                        ? s.getRewrittenInput().substring(0, 60) + "..." : s.getRewrittenInput());
            }

            if (!clarifiedText.isEmpty()) {
                // REPLANNING: ReplanExecutor 会保留已有 PENDING/INTERRUPTED 步骤，
                // 新规划的步骤追加到后面，同意图做 Intent Merge
                String completedSummary = buildCompletedStepsSummary(stepsRaw);
                String pendingSummary = buildPendingStepsSummary(stepsRaw);
                String fullMessage = clarifiedText;
                if (!completedSummary.isEmpty()) {
                    fullMessage += "\n\n【已完成步骤 — 以下意图已执行完毕，不要重复规划】\n"
                                 + completedSummary;
                }
                if (!pendingSummary.isEmpty()) {
                    fullMessage += "\n\n【待执行步骤 — 这些步骤已存在，不要重复规划，但可设依赖关系】\n"
                                 + pendingSummary;
                }
                updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.REPLANNING.name());
                updates.put(OrchestrationStateKeys.ORCH_PLAN, "");
                updates.put("messages", List.of(new UserMessage(fullMessage)));
                updates.put(OrchestrationStateKeys.LATEST_USER_INPUT, clarifiedText);
                log.info("[OrchestrationCondition] CLARIFY completed with clarifiedText → REPLANNING (clarifiedTextLen={}, hasPending={})",
                    clarifiedText.length(), !pendingSummary.isEmpty());
                log.info("[OrchestrationCondition] ★ REPLANNING fullMessage:\n{}", fullMessage);
                return updates;
            } else {
                // C4 fix: empty clarifiedText is an error condition (chatAgent produced no
                // output), NOT a "pure chat" signal. Try to recover output from clarify_result
                // state key, then fall back to a user-facing message.
                String outputContent = clarifiedText;
                if (outputContent.isEmpty()) {
                    Object clarifyResult = state.value("clarify_result").orElse(null);
                    if (clarifyResult != null) {
                        outputContent = clarifyResult instanceof org.springframework.ai.chat.messages.Message msg
                            ? msg.getText() : clarifyResult.toString();
                        log.info("[OrchestrationCondition] Recovered clarify_result from state: len={}",
                            outputContent.length());
                    }
                }
                if (outputContent.isEmpty()) {
                    outputContent = "抱歉，我暂时无法处理您的请求，请尝试重新描述您的需求。";
                    log.warn("[OrchestrationCondition] CLARIFY completed but no output captured — using fallback message");
                }
                updates.put(OrchestrationStateKeys.ORCH_OUTPUT_CONTENT, outputContent);
                updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.DONE.name());
                log.info("[OrchestrationCondition] CLARIFY completed, empty clarifiedText → complete (outputLen={})",
                    outputContent.length());
                return updates;
            }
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

    /**
     * 构建已完成步骤摘要 — 注入 REPLANNING messages，防止 PlannerAgent 重复规划已完成的意图。
     */
    private String buildCompletedStepsSummary(List<Object> steps) {
        return StepFinder.stream(steps)
            .filter(s -> s.getStatus() == StepStatus.COMPLETED)
            .map(s -> "- " + s.getStepId() + ": " + s.getIntent()
                   + "(" + s.getRewrittenInput() + ") → 已完成")
            .collect(Collectors.joining("\n"));
    }

    /**
     * 构建 PENDING/INTERRUPTED 步骤摘要 — 注入 REPLANNING messages，
     * 让 PlannerAgent 知道这些步骤已存在，不要重复规划。
     */
    private String buildPendingStepsSummary(List<Object> steps) {
        return StepFinder.stream(steps)
            .filter(s -> s.getStatus() == StepStatus.PENDING
                      || s.getStatus() == StepStatus.INTERRUPTED
                      || s.getStatus() == StepStatus.RUNNING)
            .map(s -> "- " + s.getStepId() + ": " + s.getIntent()
                   + "(" + s.getRewrittenInput() + ") → " + s.getStatus())
            .collect(Collectors.joining("\n"));
    }
}
