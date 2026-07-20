package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.orchestration.listener.StepLifecycleEventEmitter;
import com.mobileagent.app.orchestration.model.ConditionalAnswer;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.StepType;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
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

    public OrchestrationCondition(OrchestrationProperties orchestrationProperties,
                                   @Qualifier("domainChatClient") ChatClient conditionChatClient,
                                   MemorySessionStateStoreAdapter globalSessionStore,
                                   StepTypeResolver stepTypeResolver,
                                   StepLifecycleEventEmitter sseEmitter) {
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
        List<?> stepsRaw = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
        String threadId = (String) state.value(OrchestrationStateKeys.GRAPH_THREAD_ID).orElse("");

        // ── 1. 检查 L2 子图 interrupt → 标记 INTERRUPTED ──
        String waitingQuestion = (String) state.value(OrchestrationStateKeys.WAITING_QUESTION).orElse("");
        String interruptionReason = (String) state.value(OrchestrationStateKeys.INTERRUPTION_REASON).orElse("");
        if (waitingQuestion != null && !waitingQuestion.isEmpty()) {
            log.info("[checkAndRoute] L2 interrupt detected: question={}, reason={}", waitingQuestion, interruptionReason);
            OrchestrationStep currentStep = getStep(stepsRaw, currentIdx);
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
            return updates;
        }

        // ── 2. 标记当前步骤 COMPLETED 或 CANCELLED ──
        OrchestrationStep currentStep = getStep(stepsRaw, currentIdx);
        String completedStepSummary = null; // 用于 SSE COMPLETE 事件
        if (currentStep != null && currentStep.getStatus() == StepStatus.RUNNING) {
            if (currentStep.isCancelSignal()) {
                currentStep.setStatus(StepStatus.CANCELLED);
                currentStep.setCancelReason("用户主动取消");
                currentStep.setCancelSignal(false);
                log.info("[checkAndRoute] Step {} (stepId={}) marked CANCELLED (cancelSignal processed)",
                    currentIdx, currentStep.getStepId());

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
                log.info("[checkAndRoute] Step {} (stepId={}) marked COMPLETED", currentIdx, currentStep.getStepId());
                completedStepSummary = writeStepResults(state, currentStep, updates);
            }
        }

        // ★ SSE COMPLETE — 只对 COMPLETED 步骤发射，CANCELLED 步骤不发 SSE 生命周期事件
        // （和旧版一致，取消信息由 summary 汇报）
        // L2 步骤: 优先读 STEP_DISPLAY_CONTENT（L2GraphTool 写入的 output.getContent()，客户可见文本）
        //          若缺失（L2GraphTool 未被调用，如 ReactAgent 直接输出），回退到 completedStepSummary（outputKey ReactAgent 输出）
        // SKILL 步骤: 使用 completedStepSummary（outputKey ReactAgent 输出）
        if (currentStep != null && currentStep.getStatus() != StepStatus.CANCELLED && completedStepSummary != null) {
            String sseContent = null;
            if (currentStep.getStepType() == StepType.L2) {
                // 检查 L2GraphTool 是否为当前步骤调用过（STEP_SUMMARIES 有 entry）
                @SuppressWarnings("unchecked")
                Map<String, String> stepSummaries = (Map<String, String>) state.value(OrchestrationStateKeys.STEP_SUMMARIES).orElse(Map.of());
                if (stepSummaries.containsKey(currentStep.getStepId())) {
                    // L2GraphTool 被调用 → 用 STEP_DISPLAY_CONTENT（当前步骤的 content）
                    // 空串回退到 completedStepSummary（L2 子图无 content 时用 ReactAgent 输出）
                    String displayContent = state.<String>value(OrchestrationStateKeys.STEP_DISPLAY_CONTENT).orElse(null);
                    sseContent = (displayContent != null && !displayContent.isEmpty()) ? displayContent : completedStepSummary;
                } else {
                    // L2GraphTool 未被调用 → 用 fallback（outputKey ReactAgent 输出）
                    sseContent = completedStepSummary;
                }
            } else {
                sseContent = completedStepSummary;
            }
            if (sseContent != null) {
                sseEmitter.emitStepComplete(threadId, currentStep, sseContent);
            }
        }

        // ── 3. 条件评估 + 路由决策 ──

        // 3.1 Collect step results for condition evaluation
        Map<String, Object> stepResults = collectStepResults(state);
        log.info("[checkAndRoute] stepResults available: keys={}", stepResults.keySet());

        // 3.2 Collapse pure condition-evaluation steps
        collapseRedundantConditionSteps(stepsRaw, stepResults);

        // 3.3 Phase 2D: Check conditional answers
        if (currentStep != null) {
            OrchestrationStep conditionalStep = findConditionalAnswerTarget(stepsRaw, currentStep.getStepId(), stepResults);
            if (conditionalStep != null) {
                if (conditionalStep.getStatus() == StepStatus.CANCELLED) {
                    log.info("[checkAndRoute] Conditional cancel: stepId={} cancelled (condition not met)",
                        conditionalStep.getStepId());
                    updates.put(OrchestrationStateKeys.STEPS, stepsRaw);
                } else {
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
                    return updates;
                }
            }
        }

        // 4. Find next PENDING step
        int nextIdx = findNextPendingStep(stepsRaw, 0, stepResults);

        // 5. Update state — ★ 推进 CURRENT_STEP_INDEX（SSE 事件已在上文发射）
        updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, nextIdx);
        updates.put(OrchestrationStateKeys.STEP_STATUS, StepStatus.COMPLETED.name());
        updates.put(OrchestrationStateKeys.STEPS, stepsRaw);

        if (nextIdx >= 0) {
            OrchestrationStep nextStep = getStep(stepsRaw, nextIdx);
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
                return updates;
            }

            updates.put(OrchestrationStateKeys.NEXT_ACTION, "无（全部完成）");
            updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.DONE.name());
            log.info("[checkAndRoute] All steps completed");
        }

        return updates;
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
    private OrchestrationStep findConditionalAnswerTarget(List<?> steps, String completedStepId,
                                                            Map<String, Object> stepResults) {
        for (Object obj : steps) {
            if (!(obj instanceof OrchestrationStep step)) continue;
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
            boolean conditionMet = evaluateConditionalAnswerCondition(ca, steps, stepResults);
            log.info("[OrchestrationCondition] Conditional answer evaluation: stepId={}, condition='{}', result={}, cancelIfNotMet={}",
                step.getStepId(), ca.getCondition(), conditionMet, ca.isCancelIfNotMet());

            if (conditionMet) {
                return step; // Condition met → auto-resume
            } else if (ca.isCancelIfNotMet()) {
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
    private boolean areAllDependenciesMet(String dependsOnStepIds, List<?> steps) {
        for (String depId : dependsOnStepIds.split("\\s*,\\s*")) {
            if (depId.isEmpty()) continue;
            OrchestrationStep depStep = findStepById(depId.trim(), steps);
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
    private OrchestrationStep popTopInterrupted(List<?> steps) {
        OrchestrationStep top = null;
        for (Object obj : steps) {
            if (!(obj instanceof OrchestrationStep step)) continue;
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
    private void collapseRedundantConditionSteps(List<?> steps, Map<String, Object> stepResults) {
        for (Object obj : steps) {
            if (!(obj instanceof OrchestrationStep step)) continue;
            if (step.getStatus() != StepStatus.PENDING) continue;
            if (step.getCondition() == null || step.getCondition().isEmpty()) continue;
            if (step.getDependsOnStepIds() == null || step.getDependsOnStepIds().isEmpty()) continue;

            // Check if the depended-on step has the same intent
            String[] depIds = step.getDependsOnStepIds().split("\\s*,\\s*");
            boolean sameIntentAsDep = false;
            for (String depId : depIds) {
                if (depId.isEmpty()) continue;
                OrchestrationStep depStep = findStepById(depId, steps);
                if (depStep != null && step.getIntent() != null && step.getIntent().equals(depStep.getIntent())) {
                    sameIntentAsDep = true;
                    break;
                }
            }

            if (sameIntentAsDep) {
                boolean met = evaluateStepCondition(step, steps, stepResults);
                step.setStatus(met ? StepStatus.COMPLETED : StepStatus.SKIPPED);
                if (!met) step.setCancelReason("条件不满足: " + step.getCondition());
                log.info("[OrchestrationCondition] Collapsed redundant condition step: stepId={}, intent={}, condition='{}', result={}",
                    step.getStepId(), step.getIntent(), step.getCondition(), met ? "COMPLETED" : "SKIPPED");
            }
        }
    }

    // ==================== Dependency Check ====================

    /**
     * Check if a step's dependency is met.
     * Supports comma-separated dependsOnStepIds (e.g., "1,2" or "s-0,s-1").
     * ALL dependencies must be COMPLETED for the step to proceed.
     * @return true if the step has no dependency or ALL its dependencies are COMPLETED
     */
    private boolean isDependencyMet(OrchestrationStep step, List<?> allSteps) {
        String dependsOn = step.getDependsOnStepIds();
        if (dependsOn == null || dependsOn.isEmpty()) {
            return true; // No dependency
        }
        String[] depIdentifiers = dependsOn.split("\\s*,\\s*");
        for (String depId : depIdentifiers) {
            if (depId.isEmpty()) continue;
            OrchestrationStep depStep = findStepById(depId, allSteps);
            if (depStep == null || depStep.getStatus() != StepStatus.COMPLETED) {
                return false; // At least one dependency not met
            }
        }
        return true; // All dependencies met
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
     * @return true if condition is met or null/empty
     */
    private boolean evaluateStepCondition(OrchestrationStep step,
                                            List<?> allSteps, Map<String, Object> allResults) {
        Map<String, Object> scopedResults = scopeResultsForDependency(
            step.getDependsOnStepIds(), allSteps, allResults);
        return evaluateCondition(step.getCondition(), scopedResults);
    }

    /**
     * Evaluate a ConditionalAnswer's condition against scoped results.
     * Scopes to only the results from the step(s) that the answer depends on
     * (via {@code ConditionalAnswer.dependsOnStepId}).
     */
    private boolean evaluateConditionalAnswerCondition(ConditionalAnswer ca,
                                                         List<?> allSteps, Map<String, Object> allResults) {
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
                                                            List<?> allSteps, Map<String, Object> allResults) {
        if (dependsOn == null || dependsOn.isEmpty()) {
            return allResults; // No dependency — evaluate against all results
        }

        // Parse comma-separated dependency identifiers
        String[] depIdentifiers = dependsOn.split("\\s*,\\s*");
        Map<String, Object> scopedResults = new LinkedHashMap<>();
        boolean anyResolved = false;

        for (String depId : depIdentifiers) {
            if (depId.isEmpty()) continue;

            OrchestrationStep depStep = findStepById(depId, allSteps);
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

            // Add the result and its _text variant
            if (allResults.containsKey(outputKey)) {
                scopedResults.put(outputKey, allResults.get(outputKey));
                anyResolved = true;
            }
            String textKey = outputKey + "_text";
            if (allResults.containsKey(textKey)) {
                scopedResults.put(textKey, allResults.get(textKey));
            }
        }

        if (!anyResolved) {
            log.warn("[OrchestrationCondition.scopeResultsForDependency] No results resolved for dependsOn='{}', falling back to all results", dependsOn);
            return allResults; // Safe fallback — no scoping if nothing resolved
        }

        log.info("[OrchestrationCondition.scopeResultsForDependency] Scoped results: dependsOn='{}' → scopedKeys={}", dependsOn, scopedResults.keySet());
        return scopedResults;
    }

    /**
     * Find a step by stepId (like "s-0").
     */
    private OrchestrationStep findStepById(String stepId, List<?> steps) {
        for (Object obj : steps) {
            if (obj instanceof OrchestrationStep step && stepId.equals(step.getStepId())) {
                return step;
            }
        }
        return null;
    }

    // ==================== Condition Evaluation (core logic unchanged) ====================

    /**
     * Evaluate a step's condition string (e.g. "余额>50000")
     * Code-first approach: try pattern matching first, LLM fallback later.
     *
     * <p>IMPORTANT: Callers should use {@link #evaluateStepCondition} or
     * {@link #evaluateConditionalAnswerCondition} which scope results to
     * depended-on steps. Calling this directly with all stepResults may
     * produce false matches from unrelated step results.
     *
     * <p>Evaluation strategy:
     * 1. Fast path: try code-based evaluation for simple numeric comparisons (zero latency)
     * 2. LLM fallback: for complex/semantic conditions that code can't handle, call lightweight LLM
     *    (only triggered when condition exists, ~300-500ms latency)
     */
    private boolean evaluateCondition(String condition, Map<String, Object> stepResults) {
        if (condition == null || condition.isEmpty()) return true;

        // 1. Fast path: try code-based evaluation for simple numeric comparisons
        Boolean codeResult = tryCodeEvaluation(condition, stepResults);
        if (codeResult != null) {
            log.info("[OrchestrationCondition.evaluateCondition] Code path: condition='{}' → {}", condition, codeResult);
            return codeResult;
        }

        // 2. LLM fallback: for complex/semantic conditions
        log.info("[OrchestrationCondition.evaluateCondition] Code path cannot evaluate '{}', falling back to LLM", condition);
        boolean llmResult = evaluateWithLLM(condition, stepResults);
        log.info("[OrchestrationCondition.evaluateCondition] LLM path: condition='{}' → {}", condition, llmResult);
        return llmResult;
    }

    /**
     * Try code-based evaluation for simple numeric comparisons.
     * Returns null if condition is too complex for code (semantic, range, etc.).
     */
    private Boolean tryCodeEvaluation(String condition, Map<String, Object> stepResults) {
        try {
            String trimmed = condition.trim();

            // Normalize Chinese operators to symbolic form
            String normalized = trimmed
                .replaceAll("大于等于|不小于|≥", ">=")
                .replaceAll("小于等于|不超过|不大于|≤", "<=")
                .replaceAll("大于|超过|高于|多于", ">")
                .replaceAll("小于|低于|少于|不足", "<")
                .replaceAll("等于|相等|一样", "==");

            // Simple single comparison: field op number
            // Only handle the simplest case — if it has AND/且/并且/、 connectors, fall through to LLM
            if (normalized.contains("且") || normalized.contains("并且") || normalized.contains(" AND ")
                    || (normalized.contains("、") && normalized.chars().filter(c -> c == '>' || c == '<' || c == '=').count() > 1)) {
                // Complex condition — let LLM handle it
                return null;
            }

            // Order matters: check >= before >, <= before <, == last
            if (normalized.contains(">=")) {
                String[] parts = normalized.split(">=");
                if (parts.length == 2) {
                    double threshold = Double.parseDouble(parts[1].trim().replaceAll("[^0-9.]", ""));
                    return compareStepResults(stepResults, threshold, (val, thresh) -> val >= thresh);
                }
            }

            if (normalized.contains("<=")) {
                String[] parts = normalized.split("<=");
                if (parts.length == 2) {
                    double threshold = Double.parseDouble(parts[1].trim().replaceAll("[^0-9.]", ""));
                    return compareStepResults(stepResults, threshold, (val, thresh) -> val <= thresh);
                }
            }

            if (normalized.contains(">")) {
                String[] parts = normalized.split(">");
                if (parts.length == 2) {
                    double threshold = Double.parseDouble(parts[1].trim().replaceAll("[^0-9.]", ""));
                    return compareStepResults(stepResults, threshold, (val, thresh) -> val > thresh);
                }
            }

            if (normalized.contains("<")) {
                String[] parts = normalized.split("<");
                if (parts.length == 2) {
                    double threshold = Double.parseDouble(parts[1].trim().replaceAll("[^0-9.]", ""));
                    return compareStepResults(stepResults, threshold, (val, thresh) -> val < thresh);
                }
            }

            if (normalized.contains("==")) {
                String[] parts = normalized.split("==");
                if (parts.length == 2) {
                    double threshold = Double.parseDouble(parts[1].trim().replaceAll("[^0-9.]", ""));
                    return compareStepResults(stepResults, threshold, (val, thresh) ->
                        Math.abs(val - thresh) < 0.01);
                }
            }

            // Not a simple numeric comparison — fall through to LLM
            return null;
        } catch (Exception e) {
            log.debug("[OrchestrationCondition.tryCodeEvaluation] Code evaluation failed for '{}': {}", condition, e.getMessage());
            return null;
        }
    }

    /**
     * Evaluate condition using lightweight LLM call.
     * Loads prompt from prompts/orch-condition-eval.st template, renders with condition + step results.
     * Only triggered when code fast-path cannot evaluate the condition (semantic/complex conditions).
     */
    private boolean evaluateWithLLM(String condition, Map<String, Object> stepResults) {
        try {
            // Build step results summary
            StringBuilder resultsText = new StringBuilder();
            for (Map.Entry<String, Object> entry : stepResults.entrySet()) {
                String val = extractTextValue(entry.getValue());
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
                boolean result = trimmed.contains("true") && !trimmed.contains("false");
                log.info("[OrchestrationCondition.evaluateWithLLM] condition='{}', response='{}', result={}",
                    condition, trimmed, result);
                return result;
            }
        } catch (Exception e) {
            log.warn("[OrchestrationCondition.evaluateWithLLM] LLM evaluation failed for '{}': {}", condition, e.getMessage());
        }

        // LLM failed — default to false (safe: don't execute conditional step if we can't verify condition)
        return false;
    }

    /**
     * Extract text value from various result types (String, Message, Number, etc.)
     */
    private String extractTextValue(Object value) {
        if (value == null) return null;
        if (value instanceof String s) return s;
        if (value instanceof org.springframework.ai.chat.messages.Message msg) return msg.getText();
        return value.toString();
    }

    @FunctionalInterface
    private interface ThresholdComparator {
        boolean compare(double value, double threshold);
    }

    private boolean compareStepResults(Map<String, Object> stepResults, double threshold, ThresholdComparator comparator) {
        boolean anyNumberFound = false;

        for (Object val : stepResults.values()) {
            String text = null;

            if (val instanceof Number) {
                double d = ((Number) val).doubleValue();
                anyNumberFound = true;
                if (comparator.compare(d, threshold)) return true;
                continue;
            }

            if (val instanceof String) {
                text = (String) val;
            } else if (val instanceof org.springframework.ai.chat.messages.Message msg) {
                text = msg.getText();
            }

            if (text != null) {
                String normalized = text.replaceAll("(\\d),(\\d)", "$1$2");
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("[\\d]+\\.?[\\d]*").matcher(normalized);
                while (m.find()) {
                    try {
                        double d = Double.parseDouble(m.group());
                        anyNumberFound = true;
                        if (comparator.compare(d, threshold)) return true;
                    } catch (NumberFormatException ignored) {}
                }
            }
        }

        if (!anyNumberFound) {
            log.info("[OrchestrationCondition.compareStepResults] No numbers found in step results, defaulting to false");
            return false;
        }

        return false;
    }

    // ==================== Step Results Collection ====================

    /**
     * Collect step results from state for condition evaluation.
     * Gathers both explicit STEP_RESULTS and agent outputKey results (bill_result, transfer_result, etc.).
     */
    private Map<String, Object> collectStepResults(OverAllState state) {
        Map<String, Object> stepResults = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        Map<String, Object> rawResults = (Map<String, Object>) state.value(OrchestrationStateKeys.STEP_RESULTS).orElse(Map.of());
        if (rawResults != null) stepResults.putAll(rawResults);

        // Also collect agent outputKey results (bill_result, transfer_result, etc.)
        for (String key : state.data().keySet()) {
            if (key.endsWith("_result") && !stepResults.containsKey(key)) {
                Object val = state.value(key).orElse(null);
                if (val != null) {
                    stepResults.put(key, val);
                    if (val instanceof org.springframework.ai.chat.messages.Message msg) {
                        stepResults.put(key + "_text", msg.getText());
                    }
                }
            }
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
    private int findNextPendingStep(List<?> steps, int startIdx, Map<String, Object> stepResults) {
        for (int i = 0; i < steps.size(); i++) {
            OrchestrationStep step = getStep(steps, i);
            if (step == null) continue;
            if (step.getStatus() != StepStatus.PENDING && step.getStatus() != null) continue;
            if (!isDependencyMet(step, steps)) {
                log.info("[OrchestrationCondition.findNextPendingStep] Step {} (stepId={}) SKIPPED — dependency not met (dependsOnStepIds={})",
                    i, step.getStepId(), step.getDependsOnStepIds());
                continue;
            }
            if (evaluateStepCondition(step, steps, stepResults)) {
                log.info("[OrchestrationCondition.findNextPendingStep] Found PENDING step: index={} stepId={} domain={}",
                    i, step.getStepId(), step.getDomain());
                return i;
            } else {
                step.setStatus(StepStatus.SKIPPED);
                log.info("[OrchestrationCondition.findNextPendingStep] Step {} SKIPPED (condition not met: {})",
                    i, step.getCondition());
            }
        }
        return -1;
    }

    @SuppressWarnings("unchecked")
    private OrchestrationStep getStep(List<?> steps, int index) {
        if (steps == null || index < 0 || index >= steps.size()) return null;
        Object obj = steps.get(index);
        return obj instanceof OrchestrationStep ? (OrchestrationStep) obj : null;
    }

    private String describeStep(OrchestrationStep step) {
        return step != null ? step.getIntent() + "→" + step.getDescription() : "";
    }
}
