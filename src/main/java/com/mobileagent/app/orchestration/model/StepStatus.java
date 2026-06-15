package com.mobileagent.app.orchestration.model;

public enum StepStatus {
    PENDING, RUNNING, COMPLETED, INTERRUPTED, SKIPPED, FAILED,
    PARAM_FIDELITY_FAILED,
    POSTPONED,   // intent postpone
    CANCELLED,   // intent switch/cancel
    // Observability extensions
    REASONING,        // Agent is doing LLM reasoning
    TOOL_CALLING,     // Agent is calling a Tool
    WAITING_USER      // Waiting for user input (after interrupt)
}
