package com.mobilebank.memory.message;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public class MemoryRecord {

    private String uuid;
    private String sessionId;
    private String userId;
    private String msgType;
    private String content;
    private String domain;
    private String agentLevel;
    private String agent;
    private String agentId;
    private LocalDateTime timestamp;
    private Map<String, Object> extensions = new HashMap<>();

    public MemoryRecord() {
        this.uuid = UUID.randomUUID().toString();
        this.timestamp = LocalDateTime.now();
    }

    public MemoryRecord(String msgType, String content, String agentLevel, String domain,
                        String agent, String agentId, LocalDateTime timestamp) {
        this.uuid = UUID.randomUUID().toString();
        this.msgType = msgType;
        this.content = content;
        this.agentLevel = agentLevel;
        this.domain = domain;
        this.agent = agent;
        this.agentId = agentId;
        this.timestamp = timestamp;
    }

    public String getUuid() { return uuid; }
    public void setUuid(String uuid) { this.uuid = uuid; }
    public String getSessionId() { return sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }
    public String getUserId() { return userId; }
    public void setUserId(String userId) { this.userId = userId; }
    public String getMsgType() { return msgType; }
    public void setMsgType(String msgType) { this.msgType = msgType; }
    public String getContent() { return content; }
    public void setContent(String content) { this.content = content; }
    public String getDomain() { return domain; }
    public void setDomain(String domain) { this.domain = domain; }
    public String getAgentLevel() { return agentLevel; }
    public void setAgentLevel(String agentLevel) { this.agentLevel = agentLevel; }
    public String getAgent() { return agent; }
    public void setAgent(String agent) { this.agent = agent; }
    public String getAgentId() { return agentId; }
    public void setAgentId(String agentId) { this.agentId = agentId; }
    public LocalDateTime getTimestamp() { return timestamp; }
    public void setTimestamp(LocalDateTime timestamp) { this.timestamp = timestamp; }
    public Map<String, Object> getExtensions() { return extensions; }
    public void setExtensions(Map<String, Object> extensions) { this.extensions = extensions; }

    public void addExtension(String key, Object value) {
        if (this.extensions == null) { this.extensions = new HashMap<>(); }
        this.extensions.put(key, value);
    }

    public Object getExtension(String key) { return extensions != null ? extensions.get(key) : null; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        MemoryRecord that = (MemoryRecord) o;
        return uuid != null ? uuid.equals(that.uuid) : that.uuid == null;
    }

    @Override
    public int hashCode() { return uuid != null ? uuid.hashCode() : 0; }

    @Override
    public String toString() {
        return "MemoryRecord{" +
                "uuid='" + uuid + '\'' +
                ", msgType='" + msgType + '\'' +
                ", content='" + (content != null && content.length() > 50 ? content.substring(0, 50) + "..." : content) + '\'' +
                ", domain='" + domain + '\'' +
                ", agentLevel='" + agentLevel + '\'' +
                ", timestamp=" + timestamp +
                '}';
    }
}
