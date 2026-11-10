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
    private String rejectionTurnId;

    public void reject(String turnId) {
        status = StepStatus.REJECTED;
        rejectionTurnId = turnId;
    }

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

    // INSERT BEFORE / INSERT AFTER distinction
    // INSERT BEFORE (打岔): execute before INTERRUPTED step resumes → exempt from interruptedFloor
    // INSERT AFTER / original PENDING steps: subject to interruptedFloor
    // Default: false — original steps from PlanParser are INSERT AFTER (deferred by interruptedFloor).
    // INSERT steps get insertBefore=true from DecomposeOperation (set in createInsertedSteps).
    private boolean insertBefore = false;

    /**
     * Override Lombok-generated setter to auto-sanitize rewrittenInput.
     * Strips emoji and other Unicode supplementary-plane characters (code point &gt; U+FFFF)
     * that corrupt L2 input parsing and SSE delivery (e.g., 📋 U+1F4CB rendered as '?' in logs).
     * BMP characters (CJK, ASCII, etc.) are preserved.
     */
    public void setRewrittenInput(String rewrittenInput) {
        this.rewrittenInput = sanitizeRewrittenInput(rewrittenInput);
    }

    /**
     * Apply answer content to this step's rewrittenInput.
     * <ul>
     *   <li>SKILL steps with a waitingQuestion: accumulate Q&A history ("Q → A\nQ2 → A2")</li>
     *   <li>L2 steps or no question: replace rewrittenInput entirely</li>
     * </ul>
     * Both paths sanitize emoji/supplementary characters before writing.
     *
     * @param answerContent the answer content to apply; no-op if null
     */
    public void applyAnswerInput(String answerContent) {
        if (answerContent == null) return;
        String sanitized = sanitizeRewrittenInput(answerContent);
        String currentQuestion = this.waitingQuestion;
        if (this.stepType == StepType.SKILL && currentQuestion != null && !currentQuestion.isEmpty()) {
            String qaEntry = currentQuestion + " → " + sanitized;
            String existingInput = this.rewrittenInput;
            if (existingInput != null && existingInput.contains(" → ")) {
                this.rewrittenInput = existingInput + "\n" + qaEntry;
            } else {
                this.rewrittenInput = qaEntry;
            }
            log.info("[OrchestrationStep] Skill step Q&A accumulated: stepId={}, entry={}",
                this.stepId, qaEntry);
        } else {
            String oldRewrittenInput = this.rewrittenInput;
            this.rewrittenInput = sanitized;
            log.info("[OrchestrationStep] L2 step setRewrittenInput: stepId={}, oldInput='{}', newInput='{}'",
                this.stepId, oldRewrittenInput, sanitized);
        }
    }

    /**
     * Strip Unicode supplementary-plane characters (code point &gt; U+FFFF) from input.
     * <p>These are 4-byte UTF-8 characters (emoji like 📋, various symbols) that:
     * <ul>
     *   <li>Render as '?' in console/log output (encoding mismatch)</li>
     *   <li>Corrupt L2 subgraph input parsing when passed as userInput</li>
     *   <li>Break SSE event delivery (encoding errors in JSON serialization)</li>
     * </ul>
     * BMP characters (U+0000–U+FFFF) including CJK, ASCII, Latin, etc. are preserved.
     * CJK Extension B-F characters (U+20000–U+2EBEF) are also stripped, but these are
     * extremely rare in banking app input and acceptable to lose.
     *
     * @param input the raw input string, may be null
     * @return sanitized string with supplementary characters removed, or null if input was null
     */
    public static String sanitizeRewrittenInput(String input) {
        if (input == null || input.isEmpty()) return input;
        // Fast path: check if any supplementary char exists (avoid allocation for clean strings)
        boolean hasSupplementary = false;
        for (int i = 0; i < input.length(); i++) {
            if (Character.isSurrogate(input.charAt(i))) {
                hasSupplementary = true;
                break;
            }
        }
        if (!hasSupplementary) return input;
        // Slow path: filter out code points > U+FFFF (supplementary plane)
        String sanitized = input.codePoints()
            .filter(cp -> cp <= 0xFFFF)
            .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
            .toString();
        log.debug("[OrchestrationStep] Sanitized rewrittenInput: {} chars → {} chars (stripped supplementary)",
            input.length(), sanitized.length());
        return sanitized;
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
