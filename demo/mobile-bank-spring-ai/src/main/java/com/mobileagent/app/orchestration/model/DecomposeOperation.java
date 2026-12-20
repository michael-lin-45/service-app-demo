package com.mobileagent.app.orchestration.model;

import lombok.Data;

/**
 * 单个拆解操作
 */
@Data
public class DecomposeOperation {
    private String type;          // ANSWER / MERGE / INSERT / CANCEL / CANCEL_ALL / REPLAN / CONDITION
    private String intent;
    private String content;
    private String condition;
    private String dependsOnIntent;
    private String answerIfNotMet;
    private int order;
    // INSERT BEFORE (打岔): execute before INTERRUPTED step resumes → exempt from interruptedFloor
    // INSERT AFTER (顺便): execute after INTERRUPTED step completes → subject to interruptedFloor
    // Default: true — all INSERTs default to INSERT BEFORE (backward compatible)
    private boolean insertBefore = true;
}
