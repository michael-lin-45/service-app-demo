package com.mobilebank.memory.repository;

import com.mobilebank.memory.IntentKey;
import com.mobilebank.memory.MemoryRepository;
import com.mobilebank.memory.message.MemoryRecord;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

public abstract class AbstractInMemoryRepository implements MemoryRepository {

    protected static final Logger log = LoggerFactory.getLogger(AbstractInMemoryRepository.class);

    protected final ConcurrentHashMap<String, List<MemoryRecord>> messages = new ConcurrentHashMap<>();
    protected final ConcurrentHashMap<String, Map<IntentKey, Map<String, Object>>> params = new ConcurrentHashMap<>();
    protected final ConcurrentHashMap<String, AtomicBoolean> trimming = new ConcurrentHashMap<>();

    protected int maxCapacity = Integer.MAX_VALUE;
    protected static final double TRIM_THRESHOLD_RATIO = 1.1;

    protected AbstractInMemoryRepository() {}

    protected AbstractInMemoryRepository(int maxCapacity) { this.maxCapacity = maxCapacity; }

    @Override
    public void saveMessage(MemoryRecord record) { saveMessageInternal(record); }

    @Override
    public void saveMessageSync(MemoryRecord record) { saveMessageInternal(record); }

    protected void saveMessageInternal(MemoryRecord record) {
        String userId = record.getUserId();
        if (userId == null) {
            log.warn("[{}] saveMessage skipped: userId is null", getClass().getSimpleName());
            return;
        }
        messages.computeIfAbsent(userId, k -> Collections.synchronizedList(new ArrayList<>())).add(record);
        trimIfNeeded(userId);
        log.debug("[{}] saved message: userId={}, msgType={}", getClass().getSimpleName(), userId, record.getMsgType());
    }

    protected void trimIfNeeded(String userId) {
        List<MemoryRecord> userMessages = messages.get(userId);
        if (userMessages == null) { return; }
        int trimThreshold = (int) (maxCapacity * TRIM_THRESHOLD_RATIO);
        if (userMessages.size() <= trimThreshold) { return; }
        AtomicBoolean trimFlag = trimming.computeIfAbsent(userId, k -> new AtomicBoolean(false));
        if (trimFlag.compareAndSet(false, true)) {
            try {
                if (userMessages.size() > maxCapacity) {
                    synchronized (userMessages) {
                        if (userMessages.size() > maxCapacity) {
                            int toRemove = userMessages.size() - maxCapacity;
                            for (int i = 0; i < toRemove; i++) { userMessages.remove(0); }
                            log.debug("[{}] trimmed {} messages for userId={}, remaining={}",
                                    getClass().getSimpleName(), toRemove, userId, userMessages.size());
                        }
                    }
                }
            } finally { trimFlag.set(false); }
        }
    }

    @Override
    public List<MemoryRecord> loadRecentMessages(String userId, int limit) {
        if (userId == null) { return Collections.emptyList(); }
        List<MemoryRecord> userMessages = messages.getOrDefault(userId, Collections.emptyList());
        int size = userMessages.size();
        if (size == 0 || limit <= 0) { return Collections.emptyList(); }
        int fromIndex = Math.max(0, size - limit);
        List<MemoryRecord> result;
        synchronized (userMessages) { result = new ArrayList<>(userMessages.subList(fromIndex, size)); }
        result.sort(Comparator.comparing(MemoryRecord::getTimestamp));
        return result;
    }

    @Override
    public List<MemoryRecord> loadMessagesByDomain(String userId, String domain, int limit) {
        if (userId == null) { return Collections.emptyList(); }
        List<MemoryRecord> userMessages = messages.getOrDefault(userId, Collections.emptyList());
        if (userMessages.isEmpty() || limit <= 0) { return Collections.emptyList(); }
        List<MemoryRecord> filtered = new ArrayList<>();
        synchronized (userMessages) {
            for (int i = userMessages.size() - 1; i >= 0 && filtered.size() < limit; i--) {
                MemoryRecord msg = userMessages.get(i);
                if (domain == null || domain.equals(msg.getDomain())) { filtered.add(msg); }
            }
        }
        java.util.Collections.reverse(filtered);
        return filtered;
    }

    @Override
    public List<MemoryRecord> loadMessagesBySessionId(String sessionId, int limit) {
        if (sessionId == null) { return Collections.emptyList(); }
        List<MemoryRecord> filtered = new ArrayList<>();
        for (List<MemoryRecord> userMessages : messages.values()) {
            synchronized (userMessages) {
                for (MemoryRecord msg : userMessages) {
                    if (sessionId.equals(msg.getSessionId())) {
                        filtered.add(msg);
                        if (limit > 0 && filtered.size() >= limit) { break; }
                    }
                }
            }
            if (limit > 0 && filtered.size() >= limit) { break; }
        }
        filtered.sort(Comparator.comparing(MemoryRecord::getTimestamp));
        return filtered;
    }

    @Override
    public void saveParams(String userId, IntentKey key, Map<String, Object> paramsMap) { saveParamsInternal(userId, key, paramsMap); }

    @Override
    public void saveParamsSync(String userId, IntentKey key, Map<String, Object> paramsMap) { saveParamsInternal(userId, key, paramsMap); }

    protected void saveParamsInternal(String userId, IntentKey key, Map<String, Object> paramsMap) {
        params.computeIfAbsent(userId, k -> new ConcurrentHashMap<>()).put(key, paramsMap);
        log.debug("[{}] saved params: userId={}, key={}", getClass().getSimpleName(), userId, key);
    }

    @Override
    public Map<IntentKey, Map<String, Object>> loadParams(String userId) {
        return params.getOrDefault(userId, Collections.emptyMap());
    }

    @Override
    public void deleteMessagesBySession(String sessionId) {
        messages.values().forEach(messagesList -> {
            synchronized (messagesList) { messagesList.removeIf(m -> sessionId.equals(m.getSessionId())); }
        });
        log.debug("[{}] deleted messages for session: {}", getClass().getSimpleName(), sessionId);
    }

    @Override
    public void clearMessagesByUserId(String userId) {
        messages.remove(userId);
        params.remove(userId);
        log.debug("[{}] cleared messages for userId: {}", getClass().getSimpleName(), userId);
    }
}
