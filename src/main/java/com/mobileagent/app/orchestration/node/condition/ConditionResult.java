package com.mobileagent.app.orchestration.node.condition;

public enum ConditionResult {
    MET,          // Condition is satisfied
    NOT_MET,      // Condition is not satisfied
    NOT_EVALUABLE // Cannot determine — required data is missing
}
