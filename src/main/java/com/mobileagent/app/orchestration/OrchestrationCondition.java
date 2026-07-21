package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.orchestration.listener.StepLifecycleEventEmitter;
import com.mobileagent.app.orchestration.model.ConditionalAnswer;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.StepType;
import com.mobileagent.app.orchestration.condition.ConditionClassifier;
import com.mobileagent.app.orchestration.condition.ConditionClassifier.CompoundParts;
import com.mobileagent.app.orchestration.condition.ConditionFieldProviderResolver;
import com.mobileagent.app.orchestration.condition.ConditionResult;
import com.mobileagent.app.orchestration.condition.ConditionType;
import com.mobileagent.app.orchestration.condition.FieldTargetedExtractor;
import com.mobileagent.app.orchestration.condition.NumericCondition;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Condition check node — evaluates step conditions and determines next routing.
 *
 * <h3>SSE 事件发射</h3>
 * <p>本类在标记步骤 COMPLETED/INTERRUPTED 后、推进 CURRENT_STEP_INDEX 之前，
 * 调用 {@link StepLifecycleEventEmitter} 发射 SSE 事件。时序天然正确——
 * 不依赖框架 lifecycle hook 的 after() 回调时机。
 *
 * <h3>统一 Summary 写入</h3>
 * <p>conditionCheckNode 是编排路径的统一 summary 写入点 — 步骤 COMPLETED 时：
 * <ul>
 *   <li>写 STEP_RESULTS（供后续步骤引用 + 条件评估）</li>
 *   <li>写 Memory agent_summary（供 L0/PlannerAgent 对话历史读取）</li>
 * </ul>
 */
@Slf4j
@Component
public class OrchestrationCondition {

    /** domain → outputKey mapping (e.g., "BILL" → "bill_result"), derived from yml config */
    private final Map<String, String> domainToOutputKey;
    /** P2 — StepTypeResolver: intent → StepType (L2/SKILL), replaces intentTypeCache */
    private final StepTypeResolver stepTypeResolver;
    private final ChatClient conditionChatClient;
    private final MemorySessionStateStoreAdapter globalSessionStore;
    private final StepLifecycleEventEmitter sseEmitter;
    /** Resolves alias field names from the same provider intent for fallback extraction */
    private final ConditionFieldProviderResolver conditionFieldProviderResolver;

    public OrchestrationCondition(OrchestrationProperties orchestrationProperties,
                                   @Qualifier("domainChatClient") ChatClient conditionChatClient,
                                   MemorySessionStateStoreAdapter globalSessionStore,
                                   StepTypeResolver stepTypeResolver,
                                   StepLifecycleEventEmitter sseEmitter,
                                   ConditionFieldProviderResolver conditionFieldProviderResolver) {
        Map<String, String> mapping = new LinkedHashMap<>();
        for (OrchestrationProperties.AgentDefinition def : orchestrationProperties.getAgents()) {
            if (def.getDomain() != null && def.getOutputKey() != null) {
                mapping.put(def.getDomain(), def.getOutputKey());
            }
        }
        this.domainToOutputKey = mapping;

        this.conditionChatClient = conditionChatClient;
        this.globalSessionStore = globalSessionStore;
        this.stepTypeResolver = stepTypeResolver;
        this.sseEmitter = sseEmitter;
        this.conditionFieldProviderResolver = conditionFieldProviderResolver;
        log.info("[OrchestrationCondition] Domain→OutputKey mapping: {}", domainToOutputKey);
    }

    /**
     * Check conditions and determine next route.
     *
     * <p>执行顺序（时序关键）：
     * <ol>
     *   <li>标记步骤 COMPLETED/INTERRUPTED</li>
     *   <li>写 STEP_RESULTS + Memory</li>
     *   <li>★ 发射 SSE 事件（此时 CURRENT_STEP_INDEX 尚未推进，时序正确）</li>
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
        if (handleL2Interrupt(state, stepsRaw, currentIdx, threadId, updates)) {
            return updates;
        }

        // ── 2. 标记当前步骤 COMPLETED 或 CANCELLED + 发射 SSE ──
        OrchestrationStep currentStep = StepFinder.findAtIndex(stepsRaw, currentIdx).orElse(null);
        String completedStepSummary = markStepCompleted(state, currentStep, threadId, updates);

        // ── 3. 条件评估 + 路由决策 ──
        Map<String, Object> stepResults = collectStepResults(state, updates);
        if (evaluateConditionalAnswers(state, stepsRaw, currentStep, stepResults, updates)) {
            return updates;
        }

        // ── 4. 推进下一步 ──
        advanceToNextStep(stepsRaw, currentStep, stepResults, threadId, updates);
        return updates;
    }

    /**
     * 检查 L2 子图 interrupt — 若 WAITING_QUESTION 非空，标记当前步骤 INTERRUPTED 并返回 true（短路）。
     * 写入 updates: STEPS, WAITING_STEP_ID, ORCH_STATUS=WAITING_USER, SSE INTERRUPTED 事件。
     */
    private boolean handleL2Interrupt(OverAllState state, List<Object> stepsRaw, int currentIdx,
                                       String threadId, Map<String, Object> updates) {
        String waitingQuestion = (String) state.value(OrchestrationStateKeys.WAITING_QUESTION).orElse("");
        String interruptionReason = (String) state.value(OrchestrationStateKeys.INTERRUPTION_REASON).orElse("");
        if (waitingQuestion == null || waitingQuestion.isEmpty()) return false;

        log.info("[checkAndRoute] L2 interrupt detected: question={}, reason={}", waitingQuestion, interruptionReason);
        OrchestrationStep currentStep = StepFinder.findAtIndex(stepsRaw, currentIdx).orElse(null);
        if (currentStep != null) {
            currentStep.setStatus(StepStatus.INTERRUPTED);
            currentStep.setWaitingQuestion(waitingQuestion);
            @SuppressWarnings("unchecked")
            Map<String, String> stepThreadMap = (Map<String, String>) state.value(OrchestrationStateKeys.L2_STEP_THREAD_MAP).orElse(null);
            if (stepThreadMap != null && currentStep.getStepId() != null) {
                String l2ThreadId = stepThreadMap.get(currentStep.getStepId());
                if (l2ThreadId != null && !l2ThreadId.isEmpty()) {
                    currentStep.setL2ThreadId(l2ThreadId);
                    log.info("[checkAndRoute] Saved l2ThreadId={} to step stepId={}", l2ThreadId, currentStep.getStepId());
                }
            }
            updates.put(OrchestrationStateKeys.STEPS, stepsRaw);
            updates.put(OrchestrationStateKeys.WAITING_STEP_ID, currentStep.getStepId());
            // ★ SSE INTERRUPTED — 在 index 推进之前发射
            sseEmitter.emitStepInterrupted(threadId, currentStep, waitingQuestion);
        }
        updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.WAITING_USER.name());
        return true;
    }

    /**
     * 标记当前步骤 COMPLETED 或 CANCELLED，写 STEP_RESULTS，发射 SSE COMPLETE 事件。
     * @return summary text for SSE，null 表示无 summary（步骤非 RUNNING 或 CANCELLED）
     */
    private String markStepCompleted(OverAllState state,
                                      OrchestrationStep currentStep,
                                      String threadId, Map<String, Object> updates) {
        String completedStepSummary = null;
        if (currentStep == null || currentStep.getStatus() != StepStatus.RUNNING) {
            return null;
        }

        if (currentStep.isCancelSignal()) {
            currentStep.setStatus(StepStatus.CANCELLED);
            currentStep.setCancelReason("用户主动取消");
            currentStep.setCancelSignal(false);
            log.info("[checkAndRoute] Step index={} (stepId={}) marked CANCELLED (cancelSignal processed)",
                currentStep.getIndex(), currentStep.getStepId());

            // ★ CANCELLED 步骤清理垃圾 state — 防止残留数据污染后续步骤
            // 1. 清空 STEP_DISPLAY_CONTENT — 避免上一步内容残留
            updates.put(OrchestrationStateKeys.STEP_DISPLAY_CONTENT, "");
            // 2. 移除 L2_STEP_THREAD_MAP 中该步骤的 entry
            @SuppressWarnings("unchecked")
            Map<String, String> stepThreadMap = (Map<String, String>) state.value(OrchestrationStateKeys.L2_STEP_THREAD_MAP)
                .orElse(new LinkedHashMap<>());
            if (stepThreadMap.containsKey(currentStep.getStepId())) {
                Map<String, String> mutableMap = new LinkedHashMap<>(stepThreadMap);
                mutableMap.remove(currentStep.getStepId());
                updates.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, mutableMap);
                log.info("[checkAndRoute] Cleaned stepId={} from L2_STEP_THREAD_MAP (CANCELLED)", currentStep.getStepId());
            }
            // 3. 清理 WAITING 状态（可能残留）
            updates.put(OrchestrationStateKeys.WAITING_QUESTION, "");
            updates.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
            updates.put(OrchestrationStateKeys.INTERRUPTION_REASON, "");
        } else {
            currentStep.setStatus(StepStatus.COMPLETED);
            log.info("[checkAndRoute] Step index={} (stepId={}) marked COMPLETED", currentStep.getIndex(), currentStep.getStepId());
            completedStepSummary = writeStepResults(state, currentStep, updates);
        }

        // ★ SSE COMPLETE — 只对 COMPLETED 步骤发射，CANCELLED 步骤不发 SSE 生命周期事件
        if (currentStep.getStatus() != StepStatus.CANCELLED && completedStepSummary != null) {
            String sseContent = selectSseContent(state, currentStep, completedStepSummary);
            if (sseContent != null) {
                sseEmitter.emitStepComplete(threadId, currentStep, sseContent);
            }
        }

        return completedStepSummary;
    }

    /**
     * 选择 SSE COMPLETE 事件的 content。
     *
     * <p>L2 步骤：优先 STEP_DISPLAY_CONTENT（L2GraphTool 写入的客户可见文本），
     * 若缺失则回退到 completedStepSummary（outputKey ReactAgent 输出）。
     * SKILL 步骤：直接使用 completedStepSummary。
     *
     * @return SSE content string，null 表示无内容可发射
     */
    private String selectSseContent(OverAllState state, OrchestrationStep currentStep, String completedStepSummary) {
        if (currentStep.getStepType() != StepType.L2) {
            return completedStepSummary;
        }
        // L2 步骤：检查 L2GraphTool 是否为当前步骤调用过（STEP_SUMMARIES 有 entry）
        @SuppressWarnings("unchecked")
        Map<String, String> stepSummaries = (Map<String, String>) state.value(OrchestrationStateKeys.STEP_SUMMARIES).orElse(Map.of());
        if (!stepSummaries.containsKey(currentStep.getStepId())) {
            // L2GraphTool 未被调用 → 用 fallback（outputKey ReactAgent 输出）
            return completedStepSummary;
        }
        // L2GraphTool 被调用 → 用 STEP_DISPLAY_CONTENT，空串回退到 completedStepSummary
        String displayContent = state.<String>value(OrchestrationStateKeys.STEP_DISPLAY_CONTENT).orElse(null);
        return (displayContent != null && !displayContent.isEmpty()) ? displayContent : completedStepSummary;
    }

    /**
     * 评估条件性回答 — 若找到满足条件的 INTERRUPTED 步骤，设置 AUTO_RESUME 并返回 true（短路）。
     * 若条件不满足且 cancelIfNotMet=true，标记 CANCELLED 并返回 true（短路）。
     * 否则返回 false，继续推进下一步。
     */
    private boolean evaluateConditionalAnswers(OverAllState state, List<Object> stepsRaw,
                                                OrchestrationStep currentStep,
                                                Map<String, Object> stepResults,
                                                Map<String, Object> updates) {
        if (currentStep == null) return false;

        // 3.1 Collect step results for condition evaluation
        log.info("[checkAndRoute] stepResults available: keys={}", stepResults.keySet());

        // 3.2 Collapse pure condition-evaluation steps
        collapseRedundantConditionSteps(stepsRaw, stepResults);

        // 3.3 Phase 2D: Check conditional answers
        OrchestrationStep conditionalStep = findConditionalAnswerTarget(stepsRaw, currentStep.getStepId(), stepResults);
        if (conditionalStep == null) return false;

        if (conditionalStep.getStatus() == StepStatus.CANCELLED) {
            log.info("[checkAndRoute] Conditional cancel: stepId={} cancelled (condition not met)",
                conditionalStep.getStepId());
            // 短路返回：不执行 advanceToNextStep，下一轮 checkAndRoute 会重新走到 advanceToNextStep
            updates.put(OrchestrationStateKeys.STEPS, stepsRaw);
            return true;
        }

        ConditionalAnswer ca = conditionalStep.getConditionalAnswer();
        log.info("[checkAndRoute] Conditional answer met for stepId={}, condition={}, answerIfMet={}",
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
     * 推进下一步 — 查找下一个 PENDING 步骤，更新 CURRENT_STEP_INDEX。
     * 若无 PENDING 步骤，弹出 INTERRUPTED 步骤重问或标记 DONE。
     */
    private void advanceToNextStep(List<Object> stepsRaw, OrchestrationStep currentStep,
                                    Map<String, Object> stepResults, String threadId,
                                    Map<String, Object> updates) {
        int nextIdx = findNextPendingStep(stepsRaw, 0, stepResults);

        // ★ 推进 CURRENT_STEP_INDEX（SSE 事件已在上文发射）
        updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, nextIdx);
        updates.put(OrchestrationStateKeys.STEP_STATUS, StepStatus.COMPLETED.name());
        updates.put(OrchestrationStateKeys.STEPS, stepsRaw);

        if (nextIdx >= 0) {
            OrchestrationStep nextStep = StepFinder.findAtIndex(stepsRaw, nextIdx).orElse(null);
            String nextAction = nextStep != null ? describeStep(nextStep) : "";
            updates.put(OrchestrationStateKeys.NEXT_ACTION, nextAction);
            updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.EXECUTING.name());
            log.info("[checkAndRoute] Next step: index={} stepId={} domain={}",
                nextIdx, nextStep != null ? nextStep.getStepId() : "none",
                nextStep != null ? nextStep.getDomain() : "none");
        } else {
            // 没有 PENDING 步骤 — 检查是否有 INTERRUPTED 步骤需要重新询问
            OrchestrationStep interruptedStep = popTopInterrupted(stepsRaw);
            if (interruptedStep != null) {
                String reAskQuestion = interruptedStep.getWaitingQuestion() != null ? interruptedStep.getWaitingQuestion() : "";
                log.info("[checkAndRoute] Pop INTERRUPTED step → re-ask: stepId={}, waitingQuestion={}",
                    interruptedStep.getStepId(), reAskQuestion);
                updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, interruptedStep.getIndex());
                updates.put(OrchestrationStateKeys.WAITING_QUESTION, reAskQuestion);
                updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.WAITING_USER.name());
                updates.put(OrchestrationStateKeys.WAITING_STEP_ID, interruptedStep.getStepId());
                updates.put(OrchestrationStateKeys.STEPS, stepsRaw);
                // ★ SSE INTERRUPTED (re-ask) — 弹出旧中断步骤时也需要通知前端
                sseEmitter.emitStepInterrupted(threadId, interruptedStep, reAskQuestion);
                return;
            }

            updates.put(OrchestrationStateKeys.NEXT_ACTION, "无（全部完成）");
            updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.DONE.name());
            log.info("[checkAndRoute] All steps completed");
        }
    }

    /**
     * 写入 STEP_RESULTS + Memory — 步骤 COMPLETED 时的统一写入逻辑。
     *
     * @return summary text (for SSE emission), or null if no summary available
     */
    private String writeStepResults(OverAllState state, OrchestrationStep currentStep, Map<String, Object> updates) {
        @SuppressWarnings("unchecked")
        Map<String, String> stepSummaries = (Map<String, String>) state.value(OrchestrationStateKeys.STEP_SUMMARIES).orElse(new LinkedHashMap<>());
        String summary = stepSummaries.get(currentStep.getStepId());

        // SKILL/L2 步骤 fallback: STEP_SUMMARIES 只有 L2GraphTool 写入。
        // 当 L2GraphTool 未被调用时（如 ReactAgent 直接输出不调工具），从 outputKey 读取。
        if ((summary == null || summary.isEmpty())
                && (currentStep.getStepType() == StepType.SKILL || currentStep.getStepType() == StepType.L2)) {
            String outputKey = domainToOutputKey.get(currentStep.getDomain());
            if (outputKey != null && !outputKey.isEmpty()) {
                Object outputVal = state.value(outputKey).orElse(null);
                if (outputVal != null) {
                    if (outputVal instanceof org.springframework.ai.chat.messages.Message msg) {
                        summary = msg.getText();
                    } else {
                        summary = outputVal.toString();
                    }
                    log.info("[writeStepResults] SKILL fallback summary from outputKey={}: stepId={}, contentLen={}",
                        outputKey, currentStep.getStepId(), summary != null ? summary.length() : 0);
                }
            }
        }

        if (summary != null && !summary.isEmpty()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> existingResults = (Map<String, Object>) state.value(OrchestrationStateKeys.STEP_RESULTS).orElse(new LinkedHashMap<>());
            Map<String, Object> mutableResults = new LinkedHashMap<>(existingResults);
            mutableResults.put(currentStep.getStepId(), summary);
            String outputKey = domainToOutputKey.get(currentStep.getDomain());
            if (outputKey != null && !outputKey.isEmpty()) {
                mutableResults.put(outputKey, summary);
                mutableResults.put(outputKey + "_text", summary);
            }

            // Also write STEP_DISPLAY_CONTENT (client-visible natural language) into STEP_RESULTS
            // so FieldTargetedExtractor can match Chinese field names (e.g., "可用余额：78650.00元")
            // in addition to the structured format (e.g., "available=78650.00").
            // L2GraphTool writes structured summary to STEP_SUMMARIES but natural language to STEP_DISPLAY_CONTENT.
            // Without this, condition evaluation on fields like "可用余额" fails because the structured
            // output uses English keys ("available=") that Chinese field-name patterns can't match.
            String displayContent = (String) state.value(OrchestrationStateKeys.STEP_DISPLAY_CONTENT).orElse("");
            if (displayContent != null && !displayContent.isEmpty()) {
                mutableResults.put(currentStep.getStepId() + "_display", displayContent);
                if (outputKey != null && !outputKey.isEmpty()) {
                    mutableResults.put(outputKey + "_display", displayContent);
                }
            }

            updates.put(OrchestrationStateKeys.STEP_RESULTS, mutableResults);
            log.info("[writeStepResults] ========== STEP_RESULT for stepId={} intent={} ==========",
                currentStep.getStepId(), currentStep.getIntent());
            log.info("[writeStepResults]   outputKey={}  summaryLen={}  content:\n{}",
                outputKey, summary.length(), summary);
            log.info("[writeStepResults] ========== END STEP_RESULT ==========");

            String sessionId = (String) state.value(OrchestrationStateKeys.SESSION_ID).orElse("");
            if (sessionId != null && !sessionId.isEmpty()) {
                globalSessionStore.markBusinessCompleted(
                    sessionId, currentStep.getDomain(), currentStep.getIntent(),
                    currentStep.getStepId(), "ORCH_STEP", summary);
                log.info("[writeStepResults] Wrote Memory agent_summary: stepId={}, domain={}, intent={}, summaryLen={}",
                    currentStep.getStepId(), currentStep.getDomain(), currentStep.getIntent(), summary.length());
            }
        }

        return summary;
    }

    // ==================== Cancel Handling ====================

    // ==================== Phase 2D: Conditional Answer Evaluation ====================

    /**
     * Find an INTERRUPTED step whose conditionalAnswer depends on the just-completed stepId,
     * and evaluate the condition.
     *
     * <p>Supports comma-separated dependsOnStepId in ConditionalAnswer (e.g., "s-0,s-1").
     * Only evaluates when ALL depended-on steps have completed — prevents premature
     * condition evaluation before all required data is available.
     *
     * <p>Returns:
     * <ul>
     *   <li>Condition met → step (for AUTO_RESUME)</li>
     *   <li>Condition not met + cancelIfNotMet → step with status CANCELLED</li>
     *   <li>Condition not met + !cancelIfNotMet → null (fall through to popTopInterrupted)</li>
     * </ul>
     */
    private OrchestrationStep findConditionalAnswerTarget(List<Object> steps, String completedStepId,
                                                            Map<String, Object> stepResults) {
        for (OrchestrationStep step : StepFinder.stream(steps).toList()) {
            if (step.getStatus() != StepStatus.INTERRUPTED) continue;
            ConditionalAnswer ca = step.getConditionalAnswer();
            if (ca == null) continue;

            // Check if completedStepId is one of the depended-on steps
            String dependsOnStepIds = ca.getDependsOnStepId();
            if (dependsOnStepIds == null || dependsOnStepIds.isEmpty()) continue;
            if (!isDependedOnBy(completedStepId, dependsOnStepIds)) continue;

            // Check if ALL depended-on steps have completed
            if (!areAllDependenciesMet(dependsOnStepIds, steps)) {
                log.info("[OrchestrationCondition] Conditional answer not all dependencies met yet: stepId={}, dependsOn={}, completed={}",
                    step.getStepId(), dependsOnStepIds, completedStepId);
                continue;
            }

            // All dependencies met — evaluate condition with scoped results
            ConditionResult conditionResult = evaluateConditionalAnswerCondition(ca, steps, stepResults);
            log.info("[OrchestrationCondition] Conditional answer evaluation: stepId={}, condition='{}', result={}, cancelIfNotMet={}",
                step.getStepId(), ca.getCondition(), conditionResult, ca.isCancelIfNotMet());

            if (conditionResult == ConditionResult.MET) {
                return step; // Condition met → auto-resume
            } else if (conditionResult == ConditionResult.NOT_EVALUABLE) {
                // Cannot determine — clear conditionalAnswer so popTopInterrupted can recover this step.
                // Without clearing, popTopInterrupted skips steps with conditionalAnswer != null → deadlock.
                // Step stays INTERRUPTED with its waitingQuestion, so popTopInterrupted will find it and re-ask.
                log.warn("[OrchestrationCondition] Condition NOT_EVALUABLE for stepId={}, clearing conditionalAnswer (will be recovered by popTopInterrupted)",
                    step.getStepId());
                step.setConditionalAnswer(null);
                return null; // fall through — popTopInterrupted will find and re-ask
            } else {
                // NOT_MET
                if (ca.isCancelIfNotMet()) {
                    // Condition not met + "否则就算了" → cancel the step
                    step.setStatus(StepStatus.CANCELLED);
                    step.setCancelReason("条件不满足: " + ca.getCondition());
                    step.setConditionalAnswer(null);
                    log.info("[OrchestrationCondition] Condition not met + cancelIfNotMet, cancelled stepId={}, reason={}",
                        step.getStepId(), step.getCancelReason());
                    return step; // Return cancelled step so checkAndRoute can handle it
                } else {
                    // Condition not met, no cancel → clear conditional answer, fall through to popTopInterrupted
                    log.info("[OrchestrationCondition] Condition not met, clearing conditional answer for stepId={}",
                        step.getStepId());
                    step.setConditionalAnswer(null);
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * Check if completedStepId is one of the comma-separated depended-on stepIds.
     */
    private boolean isDependedOnBy(String completedStepId, String dependsOnStepIds) {
        for (String depId : dependsOnStepIds.split("\\s*,\\s*")) {
            if (completedStepId.equals(depId.trim())) return true;
        }
        return false;
    }

    /**
     * Check if ALL depended-on steps (comma-separated) have COMPLETED status.
     */
    private boolean areAllDependenciesMet(String dependsOnStepIds, List<Object> steps) {
        for (String depId : dependsOnStepIds.split("\\s*,\\s*")) {
            if (depId.isEmpty()) continue;
            OrchestrationStep depStep = StepFinder.findById(steps, depId.trim()).orElse(null);
            // COMPLETED = step executed successfully; SKIPPED = condition not met, step bypassed.
            // Both mean the dependency has resolved and won't execute, so it should not block.
            if (depStep == null
                    || (depStep.getStatus() != StepStatus.COMPLETED
                        && depStep.getStatus() != StepStatus.SKIPPED)) return false;
        }
        return true;
    }

    // ==================== INTERRUPTED Step Stack Recovery (LIFO) ====================

    /**
     * Find the top INTERRUPTED step (highest index) — stack-based recovery (LIFO by index).
     * DecomposeByIntent refactor: no level system. Resume order: highest index first
     * (last inserted → first recovered).
     * Skips steps whose conditionalAnswer is pending evaluation (handled by Phase 2D).
     */
    private OrchestrationStep popTopInterrupted(List<Object> steps) {
        OrchestrationStep top = null;
        for (OrchestrationStep step : StepFinder.stream(steps).toList()) {
            if (step.getStatus() != StepStatus.INTERRUPTED) continue;
            if (step.getConditionalAnswer() != null) {
                continue;
            }
            if (top == null || step.getIndex() > top.getIndex()) {
                top = step;
            }
        }
        return top;
    }

    // ==================== Redundant Condition Step Collapse ====================

    /**
     * Collapse redundant "condition evaluation" steps produced by the planner.
     *
     * <p>When the planner creates a separate step like "判断收入是否>10000" (same intent as
     * the data-source step, with a condition field), that step would be routed to L2 again,
     * producing duplicate output. This method detects such steps and resolves them inline:
     * evaluate the condition directly and mark COMPLETED or SKIPPED — no L2 call needed.
     *
     * <p>Detection rule: step has a condition AND its dependsOn step has the same intent.
     */
    private void collapseRedundantConditionSteps(List<Object> steps, Map<String, Object> stepResults) {
        for (OrchestrationStep step : StepFinder.stream(steps).toList()) {
            if (step.getStatus() != StepStatus.PENDING) continue;
            if (step.getCondition() == null || step.getCondition().isEmpty()) continue;
            if (step.getDependsOnStepIds() == null || step.getDependsOnStepIds().isEmpty()) continue;

            // Check if the depended-on step has the same intent
            String[] depIds = step.getDependsOnStepIds().split("\\s*,\\s*");
            boolean sameIntentAsDep = false;
            for (String depId : depIds) {
                if (depId.isEmpty()) continue;
                OrchestrationStep depStep = StepFinder.findById(steps, depId).orElse(null);
                if (depStep != null && step.getIntent() != null && step.getIntent().equals(depStep.getIntent())) {
                    sameIntentAsDep = true;
                    break;
                }
            }

            if (sameIntentAsDep) {
                ConditionResult result = evaluateStepCondition(step, steps, stepResults);
                if (result == ConditionResult.MET) {
                    step.setStatus(StepStatus.COMPLETED);
                } else if (result == ConditionResult.NOT_MET) {
                    step.setStatus(StepStatus.SKIPPED);
                    step.setCancelReason("条件不满足: " + step.getCondition());
                }
                // NOT_EVALUABLE: don't collapse, leave PENDING — condition data unavailable
                log.info("[OrchestrationCondition] Collapsed redundant condition step: stepId={}, intent={}, condition='{}', result={}",
                    step.getStepId(), step.getIntent(), step.getCondition(), result);
            }
        }
    }

    // ==================== Dependency Check ====================

    /**
     * Check if a step's dependency is met.
     * Supports comma-separated dependsOnStepIds (e.g., "1,2" or "s-0,s-1").
     * ALL dependencies must be in a terminal state (COMPLETED, SKIPPED, or CANCELLED)
     * for the step to proceed — consistent with {@link #areAllDependenciesMet}.
     * @return true if the step has no dependency or ALL its dependencies are resolved
     */
    private boolean isDependencyMet(OrchestrationStep step, List<Object> allSteps) {
        String dependsOn = step.getDependsOnStepIds();
        if (dependsOn == null || dependsOn.isEmpty()) {
            return true; // No dependency
        }
        String[] depIdentifiers = dependsOn.split("\\s*,\\s*");
        for (String depId : depIdentifiers) {
            if (depId.isEmpty()) continue;
            OrchestrationStep depStep = StepFinder.findById(allSteps, depId).orElse(null);
            if (depStep == null
                    || (depStep.getStatus() != StepStatus.COMPLETED
                        && depStep.getStatus() != StepStatus.SKIPPED
                        && depStep.getStatus() != StepStatus.CANCELLED)) {
                return false; // At least one dependency not resolved
            }
        }
        return true; // All dependencies resolved
    }

    // ==================== Scoped Condition Evaluation ====================

    /**
     * Evaluate a step's condition against scoped results.
     * Scopes to only the results from steps that the current step depends on
     * (via {@code dependsOnStepIds}), preventing false matches from unrelated
     * step results (e.g., transfer serial "TXN277519" matching "income > 100000").
     *
     * @param step The step whose condition to evaluate
     * @param allSteps All orchestration steps
     * @param allResults All step results (will be scoped before evaluation)
     * @return MET if condition is met, NOT_MET if not met, NOT_EVALUABLE if data missing; null/empty condition → MET
     */
    private ConditionResult evaluateStepCondition(OrchestrationStep step,
                                            List<Object> allSteps, Map<String, Object> allResults) {
        Map<String, Object> scopedResults = scopeResultsForDependency(
            step.getDependsOnStepIds(), allSteps, allResults);
        return evaluateCondition(step.getCondition(), scopedResults);
    }

    /**
     * Evaluate a ConditionalAnswer's condition against scoped results.
     * Scopes to only the results from the step(s) that the answer depends on
     * (via {@code ConditionalAnswer.dependsOnStepId}).
     */
    private ConditionResult evaluateConditionalAnswerCondition(ConditionalAnswer ca,
                                                         List<Object> allSteps, Map<String, Object> allResults) {
        Map<String, Object> scopedResults = scopeResultsForDependency(
            ca.getDependsOnStepId(), allSteps, allResults);
        return evaluateCondition(ca.getCondition(), scopedResults);
    }

    /**
     * Scope step results to only the depended-on step(s)' results.
     *
     * <p>Supports comma-separated dependency identifiers (e.g., "1,2" or "s-0,s-1"),
     * enabling conditions that depend on multiple steps' results.
     *
     * <p>Behavior:
     * <ul>
     *   <li>dependsOn is null/empty → return allResults (backward compatible)</li>
     *   <li>dependsOn is single value → scope to that step's result</li>
     *   <li>dependsOn is comma-separated → scope to all listed steps' results</li>
     *   <li>depended-on step not found or no outputKey mapping → return allResults (safe fallback)</li>
     * </ul>
     *
     * <p>Domain→outputKey mapping is from yml config ({@code orchestration.agents[].domain + .outputKey}),
     * NOT from naming conventions — consistent with the project's config-as-truth principle.
     */
    private Map<String, Object> scopeResultsForDependency(String dependsOn,
                                                            List<Object> allSteps, Map<String, Object> allResults) {
        if (dependsOn == null || dependsOn.isEmpty()) {
            return allResults; // No dependency — evaluate against all results
        }

        // Parse comma-separated dependency identifiers
        String[] depIdentifiers = dependsOn.split("\\s*,\\s*");
        Map<String, Object> scopedResults = new LinkedHashMap<>();
        boolean anyResolved = false;

        for (String depId : depIdentifiers) {
            if (depId.isEmpty()) continue;

            OrchestrationStep depStep = StepFinder.findById(allSteps, depId).orElse(null);
            if (depStep == null) {
                log.warn("[OrchestrationCondition] Cannot find depended-on step: {}, skipping", depId);
                continue;
            }

            String outputKey = domainToOutputKey.get(depStep.getDomain());
            if (outputKey == null) {
                log.warn("[OrchestrationCondition] No outputKey mapping for domain={}, skipping step {}",
                    depStep.getDomain(), depStep.getStepId());
                continue;
            }

            // Add the result and its _text and _display variants
            if (allResults.containsKey(outputKey)) {
                scopedResults.put(outputKey, allResults.get(outputKey));
                anyResolved = true;
            }
            String textKey = outputKey + "_text";
            if (allResults.containsKey(textKey)) {
                scopedResults.put(textKey, allResults.get(textKey));
            }
            // Also include _display variant (client-visible natural language from STEP_DISPLAY_CONTENT)
            // so FieldTargetedExtractor can match Chinese field names in natural language output
            String displayKey = outputKey + "_display";
            if (allResults.containsKey(displayKey)) {
                scopedResults.put(displayKey, allResults.get(displayKey));
            }
            // Also include stepId-level entries (s-1, s-1_display) for FieldTargetedExtractor
            String stepIdKey = depStep.getStepId();
            if (allResults.containsKey(stepIdKey)) {
                scopedResults.put(stepIdKey, allResults.get(stepIdKey));
            }
            String stepIdDisplayKey = stepIdKey + "_display";
            if (allResults.containsKey(stepIdDisplayKey)) {
                scopedResults.put(stepIdDisplayKey, allResults.get(stepIdDisplayKey));
            }
        }

        if (!anyResolved) {
            log.warn("[OrchestrationCondition.scopeResultsForDependency] No results resolved for dependsOn='{}', falling back to all results", dependsOn);
            return allResults; // Safe fallback — no scoping if nothing resolved
        }

        log.info("[OrchestrationCondition.scopeResultsForDependency] Scoped results: dependsOn='{}' → scopedKeys={}", dependsOn, scopedResults.keySet());
        return scopedResults;
    }

    // ==================== Condition Evaluation (classification-first pipeline) ====================

    /**
     * Evaluate a step's condition string using classification-first pipeline.
     *
     * <p><b>Architecture: classify → route → evaluate</b>
     * <ol>
     *   <li>Classify condition into NUMERIC / SEMANTIC / COMPOUND (examines condition string ONLY)</li>
     *   <li>NUMERIC → parse field+operator+threshold → field-targeted extraction → compare</li>
     *   <li>SEMANTIC → LLM evaluation with orch-condition-eval.st template</li>
     *   <li>COMPOUND → split on conjunctions → evaluate each sub-condition recursively → combine</li>
     * </ol>
     *
     * <p>This eliminates the old code-first approach where regex scanning ALL numbers in results
     * produced false positives (serial numbers, dates, values from unrelated fields).
     * Now, semantic conditions are never hijacked because classification happens BEFORE
     * any result inspection.
     *
     * <p>IMPORTANT: Callers should use {@link #evaluateStepCondition} or
     * {@link #evaluateConditionalAnswerCondition} which scope results to
     * depended-on steps. Calling this directly with all stepResults may
     * produce false matches from unrelated step results.
     */
    private ConditionResult evaluateCondition(String condition, Map<String, Object> stepResults) {
        if (condition == null || condition.isEmpty()) return ConditionResult.MET;

        ConditionType type = ConditionClassifier.classify(condition);
        log.info("[OrchestrationCondition.evaluateCondition] Classified: condition='{}' → type={}", condition, type);

        return switch (type) {
            case COMPOUND -> evaluateCompoundCondition(condition, stepResults);
            case NUMERIC  -> evaluateNumericCondition(condition, stepResults);
            case SEMANTIC -> evaluateWithLLM(condition, stepResults);
        };
    }

    /**
     * Evaluate a NUMERIC condition: parse field+operator+threshold, extract field value, compare.
     *
     * <p>Pipeline:
     * <ol>
     *   <li>Parse condition → NumericCondition (fieldName, operator, threshold)</li>
     *   <li>Field-targeted extraction from stepResults → Double value</li>
     *   <li>If field not found → try alias fields from the same provider intent</li>
     *   <li>Compare value against threshold</li>
     *   <li>If field and all aliases not found or parse fails → NOT_EVALUABLE (no LLM fallback for numeric)</li>
     * </ol>
     *
     * <p>This replaces the old tryCodeEvaluation + compareStepResults which scanned ALL numbers.
     * Key fix: when the field is missing, tries alias fields from the same provider intent
     * (e.g., condition="剩余金额>0" → L2 outputs "可用余额：78650.00元" → alias "可用余额" matches),
     * then returns NOT_EVALUABLE instead of falling back to LLM guessing.
     */
    private ConditionResult evaluateNumericCondition(String condition, Map<String, Object> stepResults) {
        NumericCondition parsed = NumericCondition.parse(condition);
        if (parsed == null) {
            // Parse failed — should not happen if classifier said NUMERIC, but defensive
            log.info("[OrchestrationCondition.evaluateNumericCondition] Condition classified as NUMERIC but cannot be parsed: '{}', returning NOT_EVALUABLE", condition);
            return ConditionResult.NOT_EVALUABLE;
        }

        String fieldName = parsed.fieldName();
        Double value = FieldTargetedExtractor.extract(fieldName, stepResults);

        // Field not found — try alias fields from the same provider intent
        String matchedField = fieldName;
        if (value == null) {
            List<String> aliases = conditionFieldProviderResolver.resolveAliasFields(fieldName);
            for (String alias : aliases) {
                value = FieldTargetedExtractor.extract(alias, stepResults);
                if (value != null) {
                    matchedField = alias;
                    log.info("[OrchestrationCondition.evaluateNumericCondition] Field '{}' not found, matched via alias '{}' for condition '{}'",
                        fieldName, alias, condition);
                    break;
                }
            }
        }

        if (value == null) {
            // Field and all aliases not found in results — NOT_EVALUABLE (no LLM fallback for numeric conditions)
            log.info("[OrchestrationCondition.evaluateNumericCondition] Field '{}' (and aliases) not found in step results for condition '{}', returning NOT_EVALUABLE",
                fieldName, condition);
            return ConditionResult.NOT_EVALUABLE;
        }

        boolean result = parsed.compare(value);
        log.info("[OrchestrationCondition.evaluateNumericCondition] condition='{}', field='{}', matchedAlias='{}', extractedValue={}, threshold={}, operator={} → {}",
            condition, fieldName, matchedField.equals(fieldName) ? "(exact)" : matchedField, value, parsed.threshold(), parsed.operator(), result);
        return result ? ConditionResult.MET : ConditionResult.NOT_MET;
    }

    /**
     * Evaluate a COMPOUND condition: split on conjunctions, evaluate each sub-condition, combine.
     *
     * <p>Short-circuit evaluation with tri-state logic:
     * <ul>
     *   <li>AND (且/并且/和): stops at first NOT_MET → NOT_MET; stops at first NOT_EVALUABLE → NOT_EVALUABLE
     *       (cannot determine whole condition if any part is unevaluable)</li>
     *   <li>OR (或/或者): stops at first MET → MET; if all NOT_MET → NOT_MET;
     *       if mix of NOT_MET + NOT_EVALUABLE → NOT_EVALUABLE</li>
     * </ul>
     *
     * <p>This saves LLM calls when the result is already determined by a code-evaluated part.
     */
    private ConditionResult evaluateCompoundCondition(String condition, Map<String, Object> stepResults) {
        CompoundParts parts = ConditionClassifier.splitCompound(condition);
        List<String> subConditions = parts.subConditions();
        boolean isAnd = parts.isAnd();

        log.info("[OrchestrationCondition.evaluateCompoundCondition] condition='{}', isAnd={}, parts={}", condition, isAnd, subConditions);

        boolean sawNotEvaluable = false;
        for (String subCondition : subConditions) {
            ConditionResult subResult = evaluateCondition(subCondition, stepResults);  // recursive — each part is classified independently

            if (isAnd) {
                // AND: short-circuit on NOT_MET or NOT_EVALUABLE
                if (subResult == ConditionResult.NOT_MET) {
                    log.info("[OrchestrationCondition.evaluateCompoundCondition] AND short-circuit: sub='{}' → NOT_MET, whole condition → NOT_MET", subCondition);
                    return ConditionResult.NOT_MET;
                }
                if (subResult == ConditionResult.NOT_EVALUABLE) {
                    log.info("[OrchestrationCondition.evaluateCompoundCondition] AND short-circuit: sub='{}' → NOT_EVALUABLE, whole condition → NOT_EVALUABLE", subCondition);
                    return ConditionResult.NOT_EVALUABLE;
                }
            } else {
                // OR: short-circuit on MET
                if (subResult == ConditionResult.MET) {
                    log.info("[OrchestrationCondition.evaluateCompoundCondition] OR short-circuit: sub='{}' → MET, whole condition → MET", subCondition);
                    return ConditionResult.MET;
                }
                if (subResult == ConditionResult.NOT_EVALUABLE) {
                    sawNotEvaluable = true;
                }
            }
        }

        // AND: all MET → MET. OR: all NOT_MET (or mix of NOT_MET + NOT_EVALUABLE) → NOT_MET or NOT_EVALUABLE.
        ConditionResult result;
        if (isAnd) {
            result = ConditionResult.MET;  // AND with all MET = MET
        } else {
            // OR: no MET encountered; if any NOT_EVALUABLE → NOT_EVALUABLE, else NOT_MET
            result = sawNotEvaluable ? ConditionResult.NOT_EVALUABLE : ConditionResult.NOT_MET;
        }
        log.info("[OrchestrationCondition.evaluateCompoundCondition] Final: condition='{}', isAnd={} → {}", condition, isAnd, result);
        return result;
    }

    /**
     * Evaluate condition using lightweight LLM call.
     * Loads prompt from prompts/orch-condition-eval.st template, renders with condition + step results.
     * Only triggered for SEMANTIC conditions (numeric conditions return NOT_EVALUABLE when data missing).
     *
     * <p>Response parsing (tri-state):
     * <ul>
     *   <li>"unevaluable" → NOT_EVALUABLE (LLM cannot determine — required data missing)</li>
     *   <li>"true" (without "false") → MET</li>
     *   <li>otherwise → NOT_MET</li>
     * </ul>
     *
     * <p>Exception → NOT_EVALUABLE (was: return false). This prevents false negatives when
     * LLM call fails — caller can decide to keep step PENDING instead of skipping.
     */
    private ConditionResult evaluateWithLLM(String condition, Map<String, Object> stepResults) {
        try {
            // Build step results summary
            StringBuilder resultsText = new StringBuilder();
            for (Map.Entry<String, Object> entry : stepResults.entrySet()) {
                String val = FieldTargetedExtractor.extractTextValue(entry.getValue());
                if (val != null && !val.isEmpty()) {
                    // Truncate long results to keep prompt small
                    if (val.length() > 300) val = val.substring(0, 300) + "...";
                    resultsText.append("- ").append(entry.getKey()).append(": ").append(val).append("\n");
                }
            }

            // Load and render template
            String template = com.mobileagent.app.util.TemplateUtils.loadTemplate("prompts/orch-condition-eval.st");
            String prompt = template
                .replace("{condition}", condition)
                .replace("{step_results}", resultsText.length() > 0 ? resultsText.toString() : "（无结果）");

            String response = conditionChatClient.prompt()
                .user(prompt)
                .call()
                .content();

            if (response != null) {
                String trimmed = response.trim().toLowerCase();
                ConditionResult result;
                if (trimmed.matches(".*\\bunevaluable\\b.*")) {
                    result = ConditionResult.NOT_EVALUABLE;
                } else if (trimmed.matches(".*\\btrue\\b.*") && !trimmed.matches(".*\\bfalse\\b.*")) {
                    result = ConditionResult.MET;
                } else {
                    result = ConditionResult.NOT_MET;
                }
                log.info("[OrchestrationCondition.evaluateWithLLM] condition='{}', response='{}', result={}",
                    condition, trimmed, result);
                return result;
            }
        } catch (Exception e) {
            log.warn("[OrchestrationCondition.evaluateWithLLM] LLM evaluation failed for '{}': {}", condition, e.getMessage());
        }

        // LLM failed — NOT_EVALUABLE (cannot determine; caller decides whether to skip or keep PENDING)
        return ConditionResult.NOT_EVALUABLE;
    }

    // ==================== Step Results Collection ====================

    /**
     * Collect step results from state AND pending updates for condition evaluation.
     *
     * <p>Why read updates too: {@code writeStepResults()} writes STEP_RESULTS into the {@code updates} map,
     * which hasn't been merged back into {@code state} yet (framework merges after checkAndRoute returns).
     * Reading only from {@code state} would miss the just-completed step's results, causing
     * downstream condition evaluation to see empty results and incorrectly SKIP conditional steps.
     *
     * <p>Merge strategy: start with state's STEP_RESULTS, then overlay updates' STEP_RESULTS.
     * Updates take precedence — they contain the latest (just-written) results.
     */
    private Map<String, Object> collectStepResults(OverAllState state, Map<String, Object> updates) {
        Map<String, Object> stepResults = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        Map<String, Object> rawResults = (Map<String, Object>) state.value(OrchestrationStateKeys.STEP_RESULTS).orElse(Map.of());
        if (rawResults != null) stepResults.putAll(rawResults);

        // Overlay pending updates — these contain just-written STEP_RESULTS not yet merged into state
        Object updatedResults = updates.get(OrchestrationStateKeys.STEP_RESULTS);
        if (updatedResults instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> pendingResults = (Map<String, Object>) updatedResults;
            stepResults.putAll(pendingResults);
        }

        return stepResults;
    }

    // ==================== Step Finding ====================

    /**
     * Find next PENDING step — simple index order (no level system).
     *
     * <p>DecomposeByIntent refactor: level system removed. Steps execute in index order.
     * <ul>
     *   <li>PENDING steps execute in ascending index order</li>
     *   <li>Dependency check: dependsOnStepIds must be COMPLETED before step can execute</li>
     *   <li>Condition evaluation: scoped to depended-on step's result only (not ALL results)</li>
     *   <li>Condition not met → SKIPPED</li>
     * </ul>
     */
    private int findNextPendingStep(List<Object> steps, int startIdx, Map<String, Object> stepResults) {
        for (int i = 0; i < steps.size(); i++) {
            OrchestrationStep step = StepFinder.findAtIndex(steps, i).orElse(null);
            if (step == null) continue;
            if (step.getStatus() != StepStatus.PENDING && step.getStatus() != null) continue;
            if (!isDependencyMet(step, steps)) {
                log.info("[OrchestrationCondition.findNextPendingStep] Step {} (stepId={}) SKIPPED — dependency not met (dependsOnStepIds={})",
                    i, step.getStepId(), step.getDependsOnStepIds());
                continue;
            }
            ConditionResult result = evaluateStepCondition(step, steps, stepResults);
            if (result == ConditionResult.MET) {
                log.info("[OrchestrationCondition.findNextPendingStep] Found PENDING step: index={} stepId={} domain={}",
                    i, step.getStepId(), step.getDomain());
                return i;
            } else if (result == ConditionResult.NOT_EVALUABLE) {
                // NOT_EVALUABLE: leave step PENDING (do NOT mark SKIPPED — data may become available later).
                // Consistent with collapseRedundantConditionSteps which also leaves NOT_EVALUABLE steps PENDING.
                // If this is the only remaining step, findNextPendingStep returns -1 → popTopInterrupted or DONE.
                log.warn("[OrchestrationCondition.findNextPendingStep] Step {} NOT_EVALUABLE — condition data unavailable, leaving PENDING: {}",
                    i, step.getCondition());
            } else {
                step.setStatus(StepStatus.SKIPPED);
                log.info("[OrchestrationCondition.findNextPendingStep] Step {} SKIPPED (condition not met: {})",
                    i, step.getCondition());
            }
        }
        return -1;
    }

    private String describeStep(OrchestrationStep step) {
        return step != null ? step.getIntent() + "→" + step.getDescription() : "";
    }
}
