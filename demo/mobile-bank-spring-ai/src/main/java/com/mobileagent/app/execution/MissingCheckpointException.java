package com.mobileagent.app.execution;

/**
 * A resume was attempted against a graph that owns no checkpoint for the given threadId.
 * Controlled failure: the orchestration pending pointer must be preserved.
 */
public class MissingCheckpointException extends RuntimeException {

    private final String intent;
    private final String threadId;

    public MissingCheckpointException(String intent, String threadId) {
        super("Missing Checkpoint! intent=" + intent + ", threadId=" + threadId);
        this.intent = intent;
        this.threadId = threadId;
    }

    public String getIntent() { return intent; }

    public String getThreadId() { return threadId; }
}
