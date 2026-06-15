package com.mobileagent.app.orchestration.model;

/**
 * OverAllState key constants for the orchestration StateGraph.
 * All keys use orch_ prefix for project custom keys (framework standard is "messages").
 */
public final class OrchestrationStateKeys {
    private OrchestrationStateKeys() {}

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
    public static final String L2_PENDING_THREAD_ID = "_l2_pending_threadId";

    // Internal routing signals
    public static final String REROUTE_SIGNAL = "_rerouteSignal";
    public static final String WAITING_STEP_INDEX = "orch_waitingStepIndex";
}
