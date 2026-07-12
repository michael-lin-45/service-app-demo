package com.mobilebank.memory.message;

import com.fasterxml.jackson.annotation.JsonValue;

public enum MessageType {

    USER("user", "用户输入"),
    SYSTEM("system", "LLM prompt"),
    ASSISTANT("assistant", "LLM 输出"),
    AGENT("agent", "工作流反馈给用户的输出"),
    AGENT_SUMMARY("agent_summary", "折叠后的任务摘要");

    private final String value;
    private final String description;

    MessageType(String value, String description) {
        this.value = value;
        this.description = description;
    }

    @JsonValue
    public String getValue() { return value; }
    public String getDescription() { return description; }
}
