package com.mobileagent.app.orchestration.model;

import lombok.Data;

import java.util.List;

@Data
public class OrchestrationPlan {
    private List<OrchestrationStep> steps;
    private String reasoning;  // PlannerAgent的推理过程
}
