package com.mobileagent.app.orchestration.model;

import java.util.List;
import java.util.Map;

/**
 * OverAllState key constants for the orchestration StateGraph.
 */
public final class OrchestrationStateKeys {
    private OrchestrationStateKeys() {}

    // Session identity
    public static final String SESSION_ID = "orch_sessionId";

    // Core orchestration state
    public static final String STEPS = "orch_steps";
    public static final String CURRENT_STEP_INDEX = "orch_currentStepIndex";
    public static final String STEP_RESULTS = "orch_stepResults";
    public static final String ORIGINAL_REQUEST = "orch_originalRequest";
    public static final String LATEST_USER_INPUT = "orch_latestUserInput";
    public static final String ORCH_STATUS = "orch_status";  // PLANNING / EXECUTING / WAITING_USER / REPLANNING / DONE
    public static final String WAITING_QUESTION = "orch_waitingQuestion";
    public static final String INTERRUPTION_REASON = "orch_interruptionReason";

    // Observability fields
    public static final String CURRENT_ACTION = "orch_currentAction";
    public static final String NEXT_ACTION = "orch_nextAction";
    public static final String STEP_STATUS = "orch_stepStatus";
    public static final String AGENT_PHASE = "orch_agentPhase";
    public static final String AGENT_NAME = "orch_agentName";
    public static final String CURRENT_TOOL_CALLS = "orch_currentToolCalls";

    // L2 execution status — written by L2GraphTool, read by conditionCheckNode
    public static final String STEP_L2_STATUS = "_stepL2Status";  // "COMPLETED" / "ERROR" / "INTERRUPTED"

    // 步骤级结构化摘要 — written by L2GraphTool on COMPLETED, read by StepPreparator/conditionCheckNode
    // Map<stepId, summaryText> — 供 Memory 写入 agent_summary 和后续步骤引用
    public static final String STEP_SUMMARIES = "_stepSummaries";

    // 步骤级客户可见内容 — written by L2GraphTool on COMPLETED/CANCELLED, read by StepLifecycleEventEmitter
    // String — 当前步骤的 output.getContent()，供 SSE COMPLETE 事件使用
    // 区别于 STEP_SUMMARIES：content 是客户可见文本（如"转账成功！已向..."），summary 是结构化业务摘要（供 Memory）
    public static final String STEP_DISPLAY_CONTENT = "_stepDisplayContent";

    // stepId → threadId 映射
    public static final String L2_STEP_THREAD_MAP = "_l2_stepThreadMap";

    // 步骤级等待状态
    public static final String WAITING_STEP_ID = "orch_waitingStepId";

    // 条件性回答自动恢复信号 (conditionCheckNode 设置, routeAfterCondition 消费, 下一轮 conditionCheckNode 清除)
    public static final String AUTO_RESUME_STEP_ID = "_autoResumeStepId";
    public static final String AUTO_RESUME_ANSWER = "_autoResumeAnswer";

    // Graph thread ID — OrchestrationAgent 写入，供 conditionCheckNode 内 SSE emitter 使用
    // 等价于 RunnableConfig.threadId()，但 node action 无需 RunnableConfig 即可访问
    public static final String GRAPH_THREAD_ID = "_graphThreadId";

    // L1 取消意图领养 — scanL1Interrupts 检测到取消信号时写入，StepPreparator 消费后清除
    // 类型: List<Map<String,String>> 每项含 intent/domain/threadId
    public static final String CANCELLED_L1_INTENTS = "orch_cancelledL1Intents";

    /**
     * Extract current OrchestrationStep from graph state.
     * Shared utility for OrchestrationLifecycleListener and OrchestrationCondition.
     *
     * <p>Reads {@link #CURRENT_STEP_INDEX} and returns the step at that index from
     * {@link #STEPS}. Returns {@code null} if state is malformed or index is out of bounds.
     */
    public static OrchestrationStep extractCurrentStep(Map<String, Object> state) {
        if (state == null) return null;
        try {
            Object idxObj = state.getOrDefault(CURRENT_STEP_INDEX, 0);
            int currentIdx = idxObj instanceof Number ? ((Number) idxObj).intValue() : 0;
            Object stepsObj = state.getOrDefault(STEPS, List.of());
            if (!(stepsObj instanceof List<?>)) return null;
            List<?> steps = (List<?>) stepsObj;
            if (currentIdx < 0 || currentIdx >= steps.size()) return null;
            Object obj = steps.get(currentIdx);
            return obj instanceof OrchestrationStep ? (OrchestrationStep) obj : null;
        } catch (Exception e) {
            return null;
        }
    }
}
