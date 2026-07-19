package com.mobileagent.app.orchestration.model;

public enum StepType {
    L2,    // L2 subgraph step (has dedicated LangGraph subgraph with checkpoint)
    SKILL  // Skill step (executed by ReactAgent, no subgraph checkpoint)
}
