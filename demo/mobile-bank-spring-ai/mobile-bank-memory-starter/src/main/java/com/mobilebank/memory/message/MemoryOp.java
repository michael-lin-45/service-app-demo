package com.mobilebank.memory.message;

public record MemoryOp(MessageType msgType, String content) {

    public static MemoryOp user(String content) { return new MemoryOp(MessageType.USER, content); }
    public static MemoryOp system(String content) { return new MemoryOp(MessageType.SYSTEM, content); }
    public static MemoryOp assistant(String content) { return new MemoryOp(MessageType.ASSISTANT, content); }
    public static MemoryOp agent(String content) { return new MemoryOp(MessageType.AGENT, content); }
    public static MemoryOp agentSummary(String content) { return new MemoryOp(MessageType.AGENT_SUMMARY, content); }
}
