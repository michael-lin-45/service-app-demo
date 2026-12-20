package com.mobileagent.app.orchestration.model;

/**
 * OverAllState key constants for the orchestration StateGraph.
 *
 * <p><b>Key prefix convention:</b>
 * <ul>
 *   <li>{@code orch_} — framework-visible observability &amp; control keys (e.g., orch_steps, orch_status)</li>
 *   <li>{@code _} — internal orchestration state keys, not exposed to frontend (e.g., _stepSummaries, _l2_stepThreadMap)</li>
 * </ul>
 */
public final class OrchestrationStateKeys {
    private OrchestrationStateKeys() {}

    // Session identity
    public static final String SESSION_ID = "orch_sessionId";
    // The instruction template receives these state keys as attributes; dots are invalid there.
    // These are orchestration-private aliases, not OTel attributes or L2 graph state keys.
    public static final String TURN_LOCALE = "orch_turnLocale";
    public static final String TURN_ID = "orch_turnId";
    public static final String PRODUCT_CODE = "orch_productCode";
    public static final String PRODUCT_CODES = "orch_productCodes";

    // Core orchestration state
    public static final String STEPS = "orch_steps";
    public static final String CURRENT_STEP_INDEX = "orch_currentStepIndex";
    public static final String STEP_RESULTS = "orch_stepResults";
    // Exact customer-visible COMPLETE body captured per step; never a machine summary.
    public static final String STEP_PUBLIC_RESULTS = "_stepPublicResults";
    public static final String ORIGINAL_REQUEST = "orch_originalRequest";
    // Raw caller input set by GraphRunner. LATEST_USER_INPUT may be synthesized by a graph node.
    public static final String RAW_TURN_INPUT = "_rawTurnInput";
    public static final String REJECTED_BALANCE_TOOL_STEP = "_rejectedBalanceToolStep";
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

    // 步骤级结构化摘要 — written by L2GraphTool on COMPLETED, read by StepPreparator/conditionCheckNode
    // Map<stepId, summaryText> — 供 Memory 写入 agent_summary 和后续步骤引用
    public static final String STEP_SUMMARIES = "_stepSummaries";

    // 步骤级客户可见内容 — written by L2GraphTool on COMPLETED/CANCELLED, read by StepLifecycleEventEmitter
    // String — 当前步骤的 output.getContent()，供 SSE COMPLETE 事件使用
    // 区别于 STEP_SUMMARIES：content 是客户可见文本（如"转账成功！已向..."），summary 是结构化业务摘要（供 Memory）
    public static final String STEP_DISPLAY_CONTENT = "_stepDisplayContent";

    // 最近一次由 L2 子图明确给出的业务成功结果；仅用于跨越编排汇总边界，禁止从摘要文本推断。
    public static final String LAST_BUSINESS_TYPE = "_lastBusinessType";
    public static final String LAST_BUSINESS_RESULT_CODE = "_lastBusinessResultCode";

    // stepId → threadId 映射
    public static final String L2_STEP_THREAD_MAP = "_l2_stepThreadMap";
    // stepId → (toolName + 分隔符 + threadId)；续答归属身份，只有 threadId 一致时才可信
    public static final String L2_STEP_RESUME_BINDING = "_l2_stepResumeBinding";

    // 步骤级等待状态
    public static final String WAITING_STEP_ID = "orch_waitingStepId";

    // 条件性回答自动恢复信号 (conditionCheckNode 设置, routeAfterCondition 消费, 下一轮 conditionCheckNode 清除)
    public static final String AUTO_RESUME_STEP_ID = "_autoResumeStepId";
    public static final String AUTO_RESUME_ANSWER = "_autoResumeAnswer";

    // Graph thread ID — OrchestrationAgent 写入，供 conditionCheckNode 内 SSE emitter 使用
    // 等价于 RunnableConfig.threadId()，但 node action 无需 RunnableConfig 即可访问
    public static final String GRAPH_THREAD_ID = "_graphThreadId";

    // 规划失败标记 — planFailureNode 写入，extractFinalResult 消费后返回 StreamChunk.error()
    public static final String ORCH_PLAN_FAILED = "orch_planFailed";

    // ReactAgent outputKey — 由 ReactAgent 自动写入，需注册 KeyStrategy
    public static final String ORCH_PLAN = "orch_plan";
    public static final String ORCH_OUTPUT_CONTENT = "orch_outputContent";

    // L1 取消意图领养 — scanL1Interrupts 检测到取消信号时写入，StepPreparator 消费后清除
    // 类型: List<Map<String,String>> 每项含 intent/domain/threadId
    public static final String CANCELLED_L1_INTENTS = "orch_cancelledL1Intents";
}
