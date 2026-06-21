package com.mobileagent.app.orchestration.model;

public enum StepStatus {
    PENDING, RUNNING, COMPLETED, INTERRUPTED, SKIPPED, FAILED,
    PARAM_FIDELITY_FAILED,  // FIXME: 死代码 — 全代码库无人写入 STEP_STATUS 为此值，ParameterFidelityValidator 已定义但未接入
    POSTPONED,   // intent postpone
    CANCELLED,   // intent switch/cancel
    // Observability extensions
    REASONING,        // Agent is doing LLM reasoning
    TOOL_CALLING,     // Agent is calling a Tool
    WAITING_USER      // Waiting for user input (after interrupt)
}
