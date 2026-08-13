package com.mobileagent.app.orchestration.node;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.orchestration.ClarifyPeerDomainResolver;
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
 * Handles CLARIFY step completion routing.
 *
 * <p>CLARIFY 步骤完成后：
 * <ul>
 *   <li>[CANCEL] signal → user cancelled: no remaining steps → DONE; has remaining → advance</li>
 *   <li>clarifiedText 非空 → REPLANNING（带着澄清文本回到 planNode，ReplanExecutor 保留已有步骤）</li>
 *   <li>  - 独立澄清（decompose 插入）：CLARIFY 解析出新意图 → re-plan 创建业务步骤</li>
 *   <li>  - 前置澄清（已有下游步骤）：CLARIFY 结果注入下游 → re-plan 更新下游 rewrittenInput</li>
 *   <li>clarifiedText 为空 → recover 或 complete</li>
 * </ul>
 *
 * <p>Extracted from {@link OrchestrationCondition} to reduce its cyclomatic complexity
 * and keep it focused on coordination (when to call whom), not CLARIFY business logic.
 */
@Slf4j
@Component
public class ClarifyPostHandler {

    private final ClarifyPeerDomainResolver clarifyPeerResolver;

    public ClarifyPostHandler(ClarifyPeerDomainResolver clarifyPeerResolver) {
        this.clarifyPeerResolver = clarifyPeerResolver;
    }

    /**
     * Handle CLARIFY step completion routing.
     *
     * @return true if CLARIFY was handled (caller should return updates immediately);
     *         false if current step is not a CLARIFY peer (caller should continue to step advance)
     */
    public boolean handleClarifyCompletion(OverAllState state,
                                            OrchestrationStep currentStep,
                                            List<Object> stepsRaw,
                                            Map<String, Object> stepResults,
                                            Map<String, Object> updates) {
        if (currentStep == null || !clarifyPeerResolver.isClarifyPeer(currentStep.getDomain())) {
            return false;
        }

        Object clarifiedObj = stepResults.get(currentStep.getStepId());
        String clarifiedText = clarifiedObj != null ? clarifiedObj.toString() : "";

        // 诊断日志：打印所有步骤状态，排查 CLARIFY 路由问题
        log.info("[ClarifyPostHandler] CLARIFY step completed: stepId={}, stepIdx={}, clarifiedTextLen={}",
            currentStep.getStepId(), currentStep.getIndex(), clarifiedText.length());
        for (OrchestrationStep s : StepFinder.stream(stepsRaw).toList()) {
            log.debug("[ClarifyPostHandler]   step[{}] id={} intent={} domain={} status={} rewrittenInput={}",
                s.getIndex(), s.getStepId(), s.getIntent(), s.getDomain(), s.getStatus(),
                s.getRewrittenInput() != null && s.getRewrittenInput().length() > 60
                    ? s.getRewrittenInput().substring(0, 60) + "..." : s.getRewrittenInput());
        }

        // ── [CANCEL] signal: user cancelled during CLARIFY ──
        if (clarifiedText.trim().equalsIgnoreCase("[CANCEL]")) {
            return routeCancel(state, currentStep, stepsRaw, updates);
        }

        if (!clarifiedText.isEmpty()) {
            routeToReplanning(clarifiedText, stepsRaw, updates);
            return true;
        } else {
            routeToComplete(state, updates);
            return true;
        }
    }

    /**
     * User cancelled during CLARIFY — [CANCEL] signal detected.
     * <ul>
     *   <li>No remaining PENDING steps → DONE (nothing left to do)</li>
     *   <li>Has remaining PENDING steps → return false, let stepRouter.advanceToNextStep handle them</li>
     * </ul>
     *
     * <p>Patches STEP_RESULTS and STEP_DISPLAY_CONTENT to replace the raw [CANCEL] signal
     * with a user-friendly message, preventing signal leakage to the summary/user.
     */
    private boolean routeCancel(OverAllState state, OrchestrationStep currentStep,
                                 List<Object> stepsRaw, Map<String, Object> updates) {
        // Patch step results: replace [CANCEL] signal with friendly message
        String friendlyMsg = "用户已取消该操作";
        @SuppressWarnings("unchecked")
        Map<String, Object> stepResultsMap = (Map<String, Object>) updates.get(OrchestrationStateKeys.STEP_RESULTS);
        if (stepResultsMap == null) {
            stepResultsMap = new LinkedHashMap<>();
        }
        stepResultsMap.put(currentStep.getStepId(), friendlyMsg);
        stepResultsMap.put(currentStep.getStepId() + "_display", friendlyMsg);
        updates.put(OrchestrationStateKeys.STEP_RESULTS, stepResultsMap);
        updates.put(OrchestrationStateKeys.STEP_DISPLAY_CONTENT, friendlyMsg);

        boolean hasRemainingPending = StepFinder.stream(stepsRaw)
            .anyMatch(s -> s.getStatus() == StepStatus.PENDING);

        if (!hasRemainingPending) {
            // No remaining steps → DONE with user-friendly message
            updates.put(OrchestrationStateKeys.ORCH_OUTPUT_CONTENT, "好的，已取消。");
            updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.DONE.name());
            log.info("[ClarifyPostHandler] CLARIFY [CANCEL] → no remaining PENDING → DONE");
            return true;
        } else {
            // Has remaining independent PENDING steps → fall through to normal step advancement
            log.info("[ClarifyPostHandler] CLARIFY [CANCEL] → has remaining PENDING steps → fall through to advanceToNextStep");
            return false;
        }
    }

    /**
     * REPLANNING: ReplanExecutor 会保留已有 PENDING/INTERRUPTED 步骤，
     * 新规划的步骤追加到后面，同意图做 Intent Merge。
     */
    private void routeToReplanning(String clarifiedText,
                                    List<Object> stepsRaw,
                                    Map<String, Object> updates) {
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
        log.info("[ClarifyPostHandler] CLARIFY completed with clarifiedText → REPLANNING (clarifiedTextLen={}, hasPending={})",
            clarifiedText.length(), !pendingSummary.isEmpty());
        log.debug("[ClarifyPostHandler] ★ REPLANNING fullMessage:\n{}", fullMessage);
    }

    /**
     * C4 fix: empty clarifiedText is an error condition (chatAgent produced no
     * output), NOT a "pure chat" signal. Try to recover output from clarify_result
     * state key, then fall back to a user-facing message.
     */
    private void routeToComplete(OverAllState state,
                                  Map<String, Object> updates) {
        String outputContent = "";
        Object clarifyResult = state.value("clarify_result").orElse(null);
        if (clarifyResult != null) {
            outputContent = clarifyResult instanceof org.springframework.ai.chat.messages.Message msg
                ? msg.getText() : clarifyResult.toString();
            log.info("[ClarifyPostHandler] Recovered clarify_result from state: len={}",
                outputContent.length());
        }
        if (outputContent.isEmpty()) {
            outputContent = "抱歉，我暂时无法处理您的请求，请尝试重新描述您的需求。";
            log.warn("[ClarifyPostHandler] CLARIFY completed but no output captured — using fallback message");
        }
        updates.put(OrchestrationStateKeys.ORCH_OUTPUT_CONTENT, outputContent);
        updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.DONE.name());
        log.info("[ClarifyPostHandler] CLARIFY completed, empty clarifiedText → complete (outputLen={})",
            outputContent.length());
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
