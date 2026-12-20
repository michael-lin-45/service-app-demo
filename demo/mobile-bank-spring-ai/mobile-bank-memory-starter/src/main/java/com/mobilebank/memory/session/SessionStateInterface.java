package com.mobilebank.memory.session;

import com.mobilebank.memory.compress.MessageCompressionStrategy;
import com.mobilebank.memory.IntentKey;
import com.mobilebank.memory.message.MemoryRecord;

import java.util.List;
import java.util.Map;

public interface SessionStateInterface {

    String getSessionId();
    void setSessionId(String sessionId);
    String getUserId();
    void setUserId(String userId);
    long getLastAccessTime();
    void setLastAccessTime(long lastAccessTime);
    void touch();

    List<MemoryRecord> getMessageQueue();
    int getMaxQueueSize();
    void setMaxQueueSize(int maxQueueSize);
    long getMaxContextChars();
    void setMaxContextChars(long maxContextChars);
    int getQueueVersion();
    void setQueueVersion(int queueVersion);
    void addMessage(MemoryRecord record);

    MessageCompressionStrategy getCompressionStrategy();
    void setCompressionStrategy(MessageCompressionStrategy compressionStrategy);
    List<MemoryRecord> getCompressedMessages(String domain);
    List<MemoryRecord> getCompressedMessages(String domain, long maxContextLength);
    void rebuildAfterLoad();

    Map<IntentKey, Map<String, Object>> getParams();
    void setParams(Map<IntentKey, Map<String, Object>> params);

    String getCurrentMessageLevel();
    void setCurrentMessageLevel(String currentMessageLevel);
    String getCurrentDomain();
    void setCurrentDomain(String currentDomain);
    String getCurrentAgentId();
    void setCurrentAgentId(String currentAgentId);

    void markBusinessCompleted(String domain, String agent, String agentId, String agentLevel, String summary);
}
