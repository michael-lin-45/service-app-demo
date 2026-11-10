package com.mobileagent.app.orchestration.listener;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.orchestration.DomainOutputKeyResolver;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.StepType;
import com.mobileagent.app.orchestration.model.StepResumeBindingHelper;
import com.mobileagent.app.orchestration.model.StepThreadMapHelper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Step lifecycle manager — extracted from OrchestrationCondition.
 *
 * <p>Owns the step lifecycle transitions (INTERRUPTED / COMPLETED / CANCELLED),
 * STEP_RESULTS writing, Memory agent_summary persistence, and SSE lifecycle
 * event emission. The orchestration coordinator (OrchestrationCondition) delegates
 * to this component so that condition-check node logic stays focused on routing.
 *
 * <h3>SSE 事件发射</h3>
 * <p>本组件在标记步骤 COMPLETED/INTERRUPTED 后、推进 CURRENT_STEP_INDEX 之前，
 * 调用 {@link StepLifecycleEventEmitter} 发射 SSE 事件。时序天然正确——
 * 不依赖框架 lifecycle hook 的 after() 回调时机。
 *
 * <h3>统一 Summary 写入</h3>
 * <p>本组件是编排路径的统一 summary 写入点 — 步骤 COMPLETED 时：
 * <ul>
 *   <li>写 STEP_RESULTS（供后续步骤引用 + 条件评估）</li>
 *   <li>写 Memory agent_summary（供 L0/PlannerAgent 对话历史读取）</li>
 * </ul>
 */
@Slf4j
@Component
public class StepLifecycleManager {

    private final DomainOutputKeyResolver domainOutputKeyResolver;
    private final MemorySessionStateStoreAdapter globalSessionStore;
    private final StepLifecycleEventEmitter sseEmitter;

    public StepLifecycleManager(DomainOutputKeyResolver domainOutputKeyResolver,
                                 MemorySessionStateStoreAdapter globalSessionStore,
                                 StepLifecycleEventEmitter sseEmitter) {
        this.domainOutputKeyResolver = domainOutputKeyResolver;
        this.globalSessionStore = globalSessionStore;
        this.sseEmitter = sseEmitter;
    }

    /**
     * 检查 L2 子图 interrupt — 若 WAITING_QUESTION 非空，标记当前步骤 INTERRUPTED 并返回 true（短路）。
     * 写入 updates: STEPS, WAITING_STEP_ID, ORCH_STATUS=WAITING_USER, SSE INTERRUPTED 事件。
     */
    public boolean handleL2Interrupt(OverAllState state, List<Object> stepsRaw, int currentIdx,
                                      String threadId, Map<String, Object> updates) {
        String waitingQuestion = (String) state.value(OrchestrationStateKeys.WAITING_QUESTION).orElse("");
        String interruptionReason = (String) state.value(OrchestrationStateKeys.INTERRUPTION_REASON).orElse("");
        if (waitingQuestion == null || waitingQuestion.isEmpty()) return false;

        log.info("[StepLifecycleManager] L2 interrupt detected: question={}, reason={}", waitingQuestion, interruptionReason);
        OrchestrationStep currentStep = StepFinder.findAtIndex(stepsRaw, currentIdx).orElse(null);
        if (currentStep != null) {
            currentStep.setStatus(StepStatus.INTERRUPTED);
            currentStep.setWaitingQuestion(waitingQuestion);
            Map<String, String> stepThreadMap = StepThreadMapHelper.get(state);
            if (currentStep.getStepId() != null) {
                String l2ThreadId = stepThreadMap.get(currentStep.getStepId());
                if (l2ThreadId != null && !l2ThreadId.isEmpty()) {
                    currentStep.setL2ThreadId(l2ThreadId);
                    log.info("[StepLifecycleManager] Saved l2ThreadId={} to step stepId={}", l2ThreadId, currentStep.getStepId());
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
     * <p>Side effects: mutates currentStep status, writes STEP_RESULTS/Memory, emits SSE lifecycle event.
     * <p>Early return (no-op) if currentStep is null or not RUNNING.
     */
    public void markStepCompleted(OverAllState state,
                                     OrchestrationStep currentStep,
                                     String threadId, Map<String, Object> updates) {
        if (currentStep == null || currentStep.getStatus() != StepStatus.RUNNING) {
            return;
        }

        if (currentStep.isCancelSignal()) {
            currentStep.setStatus(StepStatus.CANCELLED);
            currentStep.setCancelReason("用户主动取消");
            currentStep.setCancelSignal(false);
            log.info("[StepLifecycleManager] Step index={} (stepId={}) marked CANCELLED (cancelSignal processed)",
                currentStep.getIndex(), currentStep.getStepId());

            // ★ CANCELLED 步骤清理垃圾 state — 防止残留数据污染后续步骤
            // 1. 清空 STEP_DISPLAY_CONTENT — 避免上一步内容残留
            updates.put(OrchestrationStateKeys.STEP_DISPLAY_CONTENT, "");
            // 2. 移除 L2_STEP_THREAD_MAP 中该步骤的 entry + 续答绑定，并清 step 回退字段
            if (StepThreadMapHelper.remove(updates, StepThreadMapHelper.get(state), currentStep.getStepId())) {
                log.info("[StepLifecycleManager] Cleaned stepId={} from L2_STEP_THREAD_MAP (CANCELLED)", currentStep.getStepId());
            }
            StepResumeBindingHelper.remove(updates, StepResumeBindingHelper.get(updates, state), currentStep.getStepId());
            currentStep.setL2ThreadId(null);
            // 3. 清理 WAITING 状态（可能残留）
            updates.put(OrchestrationStateKeys.WAITING_QUESTION, "");
            updates.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
            updates.put(OrchestrationStateKeys.INTERRUPTION_REASON, "");
        } else {
            currentStep.setStatus(StepStatus.COMPLETED);
            log.info("[StepLifecycleManager] Step index={} (stepId={}) marked COMPLETED", currentStep.getIndex(), currentStep.getStepId());
            String completedStepSummary = writeStepResults(state, currentStep, updates);

            // ★ SSE COMPLETE — 只对 COMPLETED 步骤发射，CANCELLED 步骤不发 SSE 生命周期事件
            if (completedStepSummary != null) {
                String sseContent = selectSseContent(state, currentStep, completedStepSummary);
                if (sseContent != null) {
                    // Freeze the exact public body before subsequent nodes clear transient tool metadata.
                    // Keep STEP_RESULTS and Memory machine summaries unchanged.
                    Map<String, String> publicResults = new LinkedHashMap<>(state.<Map<String, String>>value(
                            OrchestrationStateKeys.STEP_PUBLIC_RESULTS).orElse(Map.of()));
                    publicResults.put(currentStep.getStepId(), sseContent);
                    updates.put(OrchestrationStateKeys.STEP_PUBLIC_RESULTS, publicResults);
                    sseEmitter.emitStepComplete(threadId, currentStep, sseContent);
                }
            }
        }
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
    String selectSseContent(OverAllState state, OrchestrationStep currentStep, String completedStepSummary) {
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
     * 写入 STEP_RESULTS + Memory — 步骤 COMPLETED 时的统一写入逻辑。
     *
     * @return summary text (for SSE emission), or null if no summary available
     */
    String writeStepResults(OverAllState state, OrchestrationStep currentStep, Map<String, Object> updates) {
        @SuppressWarnings("unchecked")
        Map<String, String> stepSummaries = (Map<String, String>) state.value(OrchestrationStateKeys.STEP_SUMMARIES).orElse(new LinkedHashMap<>());
        String summary = stepSummaries.get(currentStep.getStepId());
        boolean missingAccountToolResult = "BILL_ACCOUNT_QUERY".equals(currentStep.getIntent())
                && (summary == null || summary.isBlank());

        // SKILL/L2 步骤 fallback: STEP_SUMMARIES 只有 L2GraphTool 写入。
        // 当 L2GraphTool 未被调用时（如 ReactAgent 直接输出不调工具），从 outputKey 读取。
        if ((summary == null || summary.isEmpty())
                && (currentStep.getStepType() == StepType.SKILL || currentStep.getStepType() == StepType.L2)) {
            String outputKey = domainOutputKeyResolver.getOutputKey(currentStep.getDomain());
            if (outputKey != null && !outputKey.isEmpty()) {
                Object outputVal = state.value(outputKey).orElse(null);
                if (outputVal != null) {
                    if (outputVal instanceof org.springframework.ai.chat.messages.Message msg) {
                        summary = msg.getText();
                    } else {
                        summary = outputVal.toString();
                    }
                    log.info("[StepLifecycleManager.writeStepResults] SKILL fallback summary from outputKey={}: stepId={}, contentLen={}",
                        outputKey, currentStep.getStepId(), summary != null ? summary.length() : 0);
                }
            }
        }

        if (missingAccountToolResult) {
            // The domain output may still support the public reply, but cannot satisfy a balance condition.
            Map<String, Object> scopedResults = new LinkedHashMap<>(state.<Map<String, Object>>value(
                    OrchestrationStateKeys.STEP_RESULTS).orElse(Map.of()));
            String stepId = currentStep.getStepId();
            scopedResults.put(stepId, "");
            scopedResults.remove(stepId + "_display");
            updates.put(OrchestrationStateKeys.STEP_RESULTS, scopedResults);
            return summary;
        }

        if (summary != null && !summary.isEmpty()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> existingResults = (Map<String, Object>) state.value(OrchestrationStateKeys.STEP_RESULTS).orElse(new LinkedHashMap<>());
            Map<String, Object> mutableResults = new LinkedHashMap<>(existingResults);
            mutableResults.put(currentStep.getStepId(), summary);
            String outputKey = domainOutputKeyResolver.getOutputKey(currentStep.getDomain());
            if (outputKey != null && !outputKey.isEmpty()) {
                mutableResults.put(outputKey, summary);
            }

            // Also write STEP_DISPLAY_CONTENT (client-visible natural language) into STEP_RESULTS
            // so FieldTargetedExtractor can match Chinese field names (e.g., "可用余额：78650.00元")
            // in addition to the structured format (e.g., "available=78650.00").
            // L2GraphTool writes structured summary to STEP_SUMMARIES but natural language to STEP_DISPLAY_CONTENT.
            // Without this, condition evaluation on fields like "可用余额" fails because the structured
            // output uses English keys ("available=") that Chinese field-name patterns can't match.
            String displayContent = (String) state.value(OrchestrationStateKeys.STEP_DISPLAY_CONTENT).orElse("");
            if (!displayContent.isEmpty()) {
                mutableResults.put(currentStep.getStepId() + "_display", displayContent);
                if (outputKey != null && !outputKey.isEmpty()) {
                    mutableResults.put(outputKey + "_display", displayContent);
                }
            }

            updates.put(OrchestrationStateKeys.STEP_RESULTS, mutableResults);
            log.info("[StepLifecycleManager.writeStepResults] ========== STEP_RESULT for stepId={} intent={} ==========",
                currentStep.getStepId(), currentStep.getIntent());
            log.info("[StepLifecycleManager.writeStepResults]   outputKey={}  summaryLen={}  content:\n{}",
                outputKey, summary.length(), summary);
            log.info("[StepLifecycleManager.writeStepResults] ========== END STEP_RESULT ==========");

            String sessionId = (String) state.value(OrchestrationStateKeys.SESSION_ID).orElse("");
            if (sessionId != null && !sessionId.isEmpty()) {
                globalSessionStore.markBusinessCompleted(
                    sessionId, currentStep.getDomain(), currentStep.getIntent(),
                    currentStep.getStepId(), "ORCH_STEP", summary);
                log.info("[StepLifecycleManager.writeStepResults] Wrote Memory agent_summary: stepId={}, domain={}, intent={}, summaryLen={}",
                    currentStep.getStepId(), currentStep.getDomain(), currentStep.getIntent(), summary.length());
            }
        }

        return summary;
    }
}
