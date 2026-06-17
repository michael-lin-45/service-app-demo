package com.mobileagent.app.orchestration.model;

/**
 * OverAllState key constants for the orchestration StateGraph.
 * All keys use orch_ prefix for project custom keys (framework standard is "messages").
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
    public static final String ORCH_STATUS = "orch_status";
    public static final String REPLAN_COUNT = "orch_replanCount";
    public static final String WAITING_QUESTION = "orch_waitingQuestion";
    public static final String INTERRUPTION_REASON = "orch_interruptionReason";

    // Observability fields (Layer 2)
    public static final String CURRENT_ACTION = "orch_currentAction";
    public static final String NEXT_ACTION = "orch_nextAction";
    public static final String STEP_STATUS = "orch_stepStatus";
    public static final String AGENT_PHASE = "orch_agentPhase";
    public static final String AGENT_NAME = "orch_agentName";
    public static final String CURRENT_TOOL_CALLS = "orch_currentToolCalls";

    // L2 Flux embedding keys (v4.1 Librarian fix: must register KeyStrategy)
    public static final String L2_FLUX = "_l2_flux";
    public static final String L2_ACTIVE_DOMAIN = "_l2_active_domain";
    public static final String L2_ACTIVE_TOOL = "_l2_active_tool";
    public static final String L2_SUBGRAPH_STATUS = "_l2_subgraph_status";

    // Phase 2A: stepId → threadId 映射（替换 L2_PENDING_THREAD_ID）
    public static final String L2_STEP_THREAD_MAP = "_l2_stepThreadMap";      // Map<String, String> stepId→threadId
    @Deprecated // Phase 2A: 保留兼容，逐步迁移到 L2_STEP_THREAD_MAP
    public static final String L2_PENDING_THREAD_ID = "_l2_pending_threadId";

    // Phase 2A: 步骤级等待状态
    public static final String WAITING_STEP_ID = "orch_waitingStepId";         // 当前等待的步骤stepId

    // Phase 2D: 条件性回答自动恢复信号
    public static final String AUTO_RESUME_STEP_ID = "_autoResumeStepId";      // 自动恢复的步骤ID
    public static final String AUTO_RESUME_ANSWER = "_autoResumeAnswer";       // 自动填入的答案

    // Internal routing signals
    public static final String REROUTE_SIGNAL = "_rerouteSignal";
    public static final String WAITING_STEP_INDEX = "orch_waitingStepIndex";

    // Replan signals (打岔时planNode重新规划)
    public static final String REPLAN_LEVEL = "_replanLevel";
    public static final String REPLAN_INTERRUPTED_STEP_ID = "_replanInterruptedStepId";
    public static final String REPLAN_CONDITIONAL_ANSWER = "_replanConditionalAnswer";

    // User input classification (打岔/回答/取消的分类结果，由图内路由消费)
    public static final String INPUT_CLASSIFICATION = "_inputClassification";  // ANSWER / NEW_INTENT / NEW_INTENT_WITH_CONDITION / CANCEL / CANCEL_ALL
    public static final String INPUT_NEW_INTENT = "_inputNewIntent";           // NEW_INTENT时的意图描述
    public static final String INPUT_CONDITION = "_inputCondition";            // NEW_INTENT_WITH_CONDITION时的条件
    public static final String INPUT_ANSWER_IF_MET = "_inputAnswerIfMet";      // NEW_INTENT_WITH_CONDITION时的答案
}
