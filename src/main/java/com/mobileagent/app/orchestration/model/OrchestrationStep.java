package com.mobileagent.app.orchestration.model;

import lombok.Data;

import java.io.Serializable;
import java.util.List;

@Data
public class OrchestrationStep implements Serializable {
    private int index;
    private String domain;          // "TRANSFER" / "BILL" / "WEALTH" — from yaml, NOT hardcoded in Java
    private String intent;          // "TRANSFER_QUERY" / "TRANSFER_CONFIRM" / "BILL_QUERY"
    private String description;     // "查询收款人信息"
    private String rewrittenInput;  // 自包含输入（Agent只看到这个）
    private String condition;       // "余额>50000"
    private StepStatus status;
    private StepType type;          // EXECUTE / CLARIFY
    private String question;        // CLARIFY提问内容
    private List<String> options;   // CLARIFY选项
    private String dependsOnStepIndex;
    private String cancelReason;
    private String nodeId;          // 对应的graph nodeId（如"transfer_agent"）— dynamic from yaml
}
