package com.mobileagent.app.orchestration.tool;

/**
 * A pending L2 step is bound to a different tool graph. Resuming it through the caller's
 * graph is rejected; the pending pointer stays intact for the owning graph.
 */
public class L2ResumeOwnershipException extends RuntimeException {

    private final String stepId;
    private final String owner;
    private final String caller;
    private final String threadId;

    public L2ResumeOwnershipException(String stepId, String owner, String caller, String threadId) {
        super("Resume rejected: stepId=" + stepId + ", owner=" + owner + ", caller=" + caller
                + ", threadId=" + threadId);
        this.stepId = stepId;
        this.owner = owner;
        this.caller = caller;
        this.threadId = threadId;
    }

    public String getStepId() { return stepId; }

    public String getOwner() { return owner; }

    public String getCaller() { return caller; }

    public String getThreadId() { return threadId; }
}
