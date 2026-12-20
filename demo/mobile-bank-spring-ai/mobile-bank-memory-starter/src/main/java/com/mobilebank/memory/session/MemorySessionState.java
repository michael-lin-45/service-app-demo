package com.mobilebank.memory.session;

import com.mobilebank.memory.compress.MessageCompressionStrategy;
import com.mobilebank.memory.compress.NoOpCompressionStrategy;
import com.mobilebank.memory.IntentKey;
import com.mobilebank.memory.message.MemoryRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 会话状态实现 - 管理单个会话的消息队列、压缩和参数
 *
 * D5: fullMessageQueue deleted (dead code)
 */
public class MemorySessionState implements SessionStateInterface {

    private static final Logger log = LoggerFactory.getLogger(MemorySessionState.class);

    private String sessionId;
    private String userId;
    private long lastAccessTime;

    private final List<MemoryRecord> messageQueue = new ArrayList<>();
    private int maxQueueSize = 200;
    private long maxContextChars = 4000;
    private int queueVersion = 0;

    private String currentMessageLevel;
    private String currentDomain;
    private String currentAgentId;

    // D5: fullMessageQueue DELETED — was dead code
    private MessageCompressionStrategy compressionStrategy;

    private final Map<IntentKey, Map<String, Object>> params = new HashMap<>();

    private class CacheEntry {
        final String domain;
        final long maxContextChars;
        final List<MemoryRecord> compressedMessages;

        CacheEntry(String domain, long maxContextChars, List<MemoryRecord> compressedMessages) {
            this.domain = domain;
            this.maxContextChars = maxContextChars;
            this.compressedMessages = compressedMessages;
        }
    }

    private CacheEntry cacheEntry;
    private int maxCacheEntries = 100;

    public MemorySessionState() {
        this.lastAccessTime = System.currentTimeMillis();
    }

    public MemorySessionState(String sessionId) {
        this.sessionId = sessionId;
        this.lastAccessTime = System.currentTimeMillis();
    }

    @Override
    public void touch() {
        this.lastAccessTime = System.currentTimeMillis();
    }

    @Override
    public synchronized void addMessage(MemoryRecord record) {
        if (record == null) {
            return;
        }
        record.setSessionId(sessionId);
        record.setUserId(userId);
        messageQueue.add(record);

        if (messageQueue.size() > maxQueueSize) {
            MemoryRecord removed = messageQueue.remove(0);
            log.trace("[MemorySessionState] removed oldest message: {}", removed.getUuid());
        }

        // D5: fullMessageQueue code DELETED
        onMessageAdded(record);
        queueVersion++;

        if (compressionStrategy != null && compressionStrategy instanceof com.mobilebank.memory.compress.BankingCompressionStrategy) {
            ((com.mobilebank.memory.compress.BankingCompressionStrategy) compressionStrategy).processMessage(record);
        }
    }

    protected void onMessageAdded(MemoryRecord record) {
    }

    @Override
    public void markBusinessCompleted(String domain, String agent, String agentId, String agentLevel, String summary) {
        MemoryRecord summaryRecord = new MemoryRecord(
                "agent_summary", summary, agentLevel, domain, agent, agentId, LocalDateTime.now());
        summaryRecord.setSessionId(sessionId);
        summaryRecord.setUserId(userId);
        addMessage(summaryRecord);
    }

    @Override
    public List<MemoryRecord> getCompressedMessages(String domain) {
        return getCompressedMessages(domain, maxContextChars);
    }

    @Override
    public synchronized List<MemoryRecord> getCompressedMessages(String businessDomain, long maxContextLength) {
        if (cacheEntry != null &&
            (businessDomain == null ? cacheEntry.domain == null : businessDomain.equals(cacheEntry.domain)) &&
            cacheEntry.maxContextChars == maxContextLength) {
            return new ArrayList<>(cacheEntry.compressedMessages);
        }

        List<MemoryRecord> messages;
        if (compressionStrategy != null) {
            com.mobilebank.memory.compress.MessageCompressionStrategy.CompressionContext ctx =
                    new com.mobilebank.memory.compress.MessageCompressionStrategy.CompressionContext(businessDomain, currentMessageLevel);
            messages = compressionStrategy.compress(new ArrayList<>(messageQueue), ctx);
        } else {
            messages = new ArrayList<>(messageQueue);
        }

        List<MemoryRecord> result = trimToContextLength(messages, businessDomain, maxContextLength);
        cacheEntry = new CacheEntry(businessDomain, maxContextLength, new ArrayList<>(result));
        return result;
    }

    private List<MemoryRecord> trimToContextLength(List<MemoryRecord> messages, String domain, long maxContextChars) {
        if (messages.isEmpty()) { return messages; }
        List<MemoryRecord> filtered = filterByDomain(messages, domain);
        if (filtered.isEmpty()) { return messages.subList(0, Math.min(1, messages.size())); }
        long totalChars = calculateTotalChars(filtered);
        if (totalChars <= maxContextChars) { return filtered; }
        List<MemoryRecord> result = new ArrayList<>(filtered);
        boolean removed;
        do {
            removed = false;
            int summaryIndex = findOldestSummaryToRemove(result, domain);
            if (summaryIndex >= 0) {
                result.remove(summaryIndex);
                removed = true;
                if (calculateTotalChars(result) <= maxContextChars) { break; }
            }
        } while (removed);
        if (calculateTotalChars(result) > maxContextChars && result.size() > 1) {
            while (result.size() > 1 && calculateTotalChars(result) > maxContextChars) { result.remove(0); }
        }
        return result;
    }

    private long calculateTotalChars(List<MemoryRecord> messages) {
        return messages.stream().mapToLong(m -> m.getContent() != null ? m.getContent().length() : 0).sum();
    }

    private int findOldestSummaryToRemove(List<MemoryRecord> messages, String domain) {
        for (int i = 0; i < messages.size(); i++) {
            MemoryRecord msg = messages.get(i);
            if ("agent_summary".equals(msg.getMsgType())) {
                if (domain == null || domain.equals(msg.getDomain())) { return i; }
            }
        }
        return -1;
    }

    protected List<MemoryRecord> filterByDomain(List<MemoryRecord> messages, String domain) {
        if (domain == null) { return new ArrayList<>(messages); }
        return messages.stream()
                .filter(m -> domain.equals(m.getDomain()) || m.getDomain() == null)
                .collect(Collectors.toList());
    }

    @Override
    public void rebuildAfterLoad() {
        log.debug("[MemorySessionState] rebuildAfterLoad: sessionId={}, messageCount={}", sessionId, messageQueue.size());
        if (compressionStrategy != null) {
            com.mobilebank.memory.compress.MessageCompressionStrategy.CompressionContext ctx =
                    new com.mobilebank.memory.compress.MessageCompressionStrategy.CompressionContext(currentDomain, currentMessageLevel);
            compressionStrategy.rebuildFromMessages(new ArrayList<>(messageQueue), ctx);
        }
    }

    // ==================== Getters/Setters ====================
    @Override public String getSessionId() { return sessionId; }
    @Override public void setSessionId(String sessionId) { this.sessionId = sessionId; }
    @Override public String getUserId() { return userId; }
    @Override public void setUserId(String userId) { this.userId = userId; }
    @Override public long getLastAccessTime() { return lastAccessTime; }
    @Override public void setLastAccessTime(long lastAccessTime) { this.lastAccessTime = lastAccessTime; }
    @Override public List<MemoryRecord> getMessageQueue() { return messageQueue; }
    @Override public int getMaxQueueSize() { return maxQueueSize; }
    @Override public void setMaxQueueSize(int maxQueueSize) { this.maxQueueSize = maxQueueSize; }
    @Override public long getMaxContextChars() { return maxContextChars; }
    @Override public void setMaxContextChars(long maxContextChars) { this.maxContextChars = maxContextChars; }
    @Override public int getQueueVersion() { return queueVersion; }
    @Override public void setQueueVersion(int queueVersion) { this.queueVersion = queueVersion; }
    @Override public Map<IntentKey, Map<String, Object>> getParams() { return params; }
    @Override public void setParams(Map<IntentKey, Map<String, Object>> params) {
        this.params.clear();
        if (params != null) { this.params.putAll(params); }
    }
    @Override public String getCurrentMessageLevel() { return currentMessageLevel; }
    @Override public void setCurrentMessageLevel(String currentMessageLevel) { this.currentMessageLevel = currentMessageLevel; }
    @Override public String getCurrentDomain() { return currentDomain; }
    @Override public void setCurrentDomain(String currentDomain) { this.currentDomain = currentDomain; }
    @Override public String getCurrentAgentId() { return currentAgentId; }
    @Override public void setCurrentAgentId(String currentAgentId) { this.currentAgentId = currentAgentId; }
    @Override public MessageCompressionStrategy getCompressionStrategy() { return compressionStrategy; }
    @Override public void setCompressionStrategy(MessageCompressionStrategy compressionStrategy) {
        this.compressionStrategy = compressionStrategy != null ? compressionStrategy : new NoOpCompressionStrategy();
    }
    public int getMaxCacheEntries() { return maxCacheEntries; }
    public void setMaxCacheEntries(int maxCacheEntries) { this.maxCacheEntries = maxCacheEntries; }
}
