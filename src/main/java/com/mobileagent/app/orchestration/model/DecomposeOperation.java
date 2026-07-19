package com.mobileagent.app.orchestration.model;

import lombok.Data;

/**
 * 单个拆解操作
 */
@Data
public class DecomposeOperation {
    String type;          // ANSWER / MERGE / INSERT / CANCEL / CANCEL_ALL / REPLAN / CONDITION
    String intent;
    String content;
    String condition;
    String dependsOnIntent;
    String answerIfNotMet;
    int order;
}
