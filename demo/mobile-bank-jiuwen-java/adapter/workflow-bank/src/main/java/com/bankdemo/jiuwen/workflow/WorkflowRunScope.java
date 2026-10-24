/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import java.util.Objects;

/**
 * Full trusted identity of one Workflow run (Task 4, WF-09).
 *
 * <p>Every field is generated or verified at the server's admitted request boundary;
 * nothing here comes from client metadata. Parentage is a property of the run layer:
 * a child run carries the parent run id and never becomes a second top-level run.</p>
 *
 * @param runId        server-generated unique run id
 * @param parentRunId  parent run id for child workflows, {@code null} at top level
 * @param systemKey    business system (fixed by the deployment)
 * @param producer     trusted producer (fixed by the deployment)
 * @param sessionId    admitted session id
 * @param inputTurnId  admitted input turn id
 * @param traceId      trace id bound at the observation boundary, may be {@code null}
 */
public record WorkflowRunScope(String runId, String parentRunId, String systemKey, String producer,
                               String sessionId, String inputTurnId, String traceId) {

    public WorkflowRunScope {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(systemKey, "systemKey");
        Objects.requireNonNull(producer, "producer");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(inputTurnId, "inputTurnId");
    }

    /** Child scope of this run; keeps system/producer/session/turn/trace, new run id. */
    public WorkflowRunScope child(String childRunId) {
        return new WorkflowRunScope(Objects.requireNonNull(childRunId), runId,
                systemKey, producer, sessionId, inputTurnId, traceId);
    }

    /** Minimal scope for the Task 2/3 deterministic fixtures. */
    public static WorkflowRunScope minimal(String runId) {
        return new WorkflowRunScope(runId, null, "mobile-bank-jiuwen-java",
                "mobile-bank-jiuwen-java-workflow", "sid-" + runId, "turn-" + runId, null);
    }
}
