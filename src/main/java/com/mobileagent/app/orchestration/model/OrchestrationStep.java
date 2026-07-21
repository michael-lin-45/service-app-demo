package com.mobileagent.app.orchestration.model;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;

import java.io.Serializable;

@Data
@Slf4j
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "@type", defaultImpl = OrchestrationStep.class)
@JsonTypeName("orchestrationStep")
public class OrchestrationStep implements Serializable {
    private String stepId;          // 编排内唯一稳定ID，如 "s-0"(初始计划), "s-ins-0"(运行时插入)
    private int index;              // 位置序号（插入步骤后可能变化）
    private String domain;          // "TRANSFER" / "BILL" / "WEALTH" — from yaml, NOT hardcoded in Java
    private String intent;          // "TRANSFER_QUERY" / "TRANSFER_CONFIRM" / "BILL_QUERY"
    private String description;     // "查询收款人信息"
    private String rewrittenInput;  // 自包含输入（Agent只看到这个）
    private String condition;       // "余额>50000"
    private StepStatus status;
    private String dependsOnStepIds;
    private String cancelReason;
    private StepType stepType;            // P2 — Step type for explicit L2/SKILL distinction (replaces l2ThreadId proxy)

    // Phase 2A — stepId线程管理 + 打岔恢复
    private String waitingQuestion;            // L2中断时保存的问题（从全局WAITING_QUESTION移到步骤级）
    private String l2ThreadId;                 // L2子图的threadId — 存在步骤上而非图级stepThreadMap，避免框架状态丢失

    // Phase 2D — 条件性回答（打岔+条件时设置）
    private ConditionalAnswer conditionalAnswer; // 条件性回答（如"如果收入>10000就转5000"）

    // Phase 2E — L1 取消意图领养信号
    // 由 StepPreparator 在处理 CANCELLED_L1_INTENTS 时设置，
    // L2GraphTool 检测到此信号后调用 GES cancelAndResumeGraph 接口
    // 注入 _cancelSignal=true 到 L2 子图 state，让子图走 cancelExecution 干净终止
    private boolean cancelSignal;

    /**
     * Apply answer content to this step's rewrittenInput.
     * <ul>
     *   <li>SKILL steps with a waitingQuestion: accumulate Q&A history ("Q → A\nQ2 → A2")</li>
     *   <li>L2 steps or no question: replace rewrittenInput entirely</li>
     * </ul>
     *
     * @param answerContent the answer content to apply; no-op if null
     */
    public void applyAnswerInput(String answerContent) {
        if (answerContent == null) return;
        String currentQuestion = this.waitingQuestion;
        if (this.stepType == StepType.SKILL && currentQuestion != null && !currentQuestion.isEmpty()) {
            String qaEntry = currentQuestion + " → " + answerContent;
            String existingInput = this.rewrittenInput;
            if (existingInput != null && existingInput.contains(" → ")) {
                this.rewrittenInput = existingInput + "\n" + qaEntry;
            } else {
                this.rewrittenInput = qaEntry;
            }
            log.info("[OrchestrationAgent] Skill step Q&A accumulated: stepId={}, entry={}",
                this.stepId, qaEntry);
        } else {
            String oldRewrittenInput = this.rewrittenInput;
            this.rewrittenInput = answerContent;
            log.info("[OrchestrationAgent] L2 step setRewrittenInput: stepId={}, oldInput='{}', newInput='{}'",
                this.stepId, oldRewrittenInput, answerContent);
        }
    }

    /**
     * Human-readable description for observability (CURRENT_ACTION, NEXT_ACTION).
     * Format: "INTENT→description". Uses defensive defaults for null/empty fields.
     *
     * @return formatted description, never null or "null→null"
     */
    public String describe() {
        String i = (intent != null && !intent.isEmpty()) ? intent : "UNKNOWN";
        String d = (description != null && !description.isEmpty()) ? description : "(no description)";
        return i + "→" + d;
    }
}
