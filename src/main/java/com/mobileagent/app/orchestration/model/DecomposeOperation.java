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
}
