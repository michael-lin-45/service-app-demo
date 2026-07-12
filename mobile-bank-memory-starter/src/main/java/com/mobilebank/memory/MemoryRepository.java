package com.mobilebank.memory;

import com.mobilebank.memory.message.MemoryRecord;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

public interface MemoryRepository {

    void saveMessage(MemoryRecord record);
    void saveMessageSync(MemoryRecord record);

    default CompletableFuture<Void> saveMessageAsync(MemoryRecord record) {
        return CompletableFuture.runAsync(() -> saveMessage(record));
    }

    List<MemoryRecord> loadRecentMessages(String userId, int limit);
    List<MemoryRecord> loadMessagesByDomain(String userId, String domain, int limit);
    List<MemoryRecord> loadMessagesBySessionId(String sessionId, int limit);

    void saveParams(String userId, IntentKey key, Map<String, Object> params);
    void saveParamsSync(String userId, IntentKey key, Map<String, Object> params);

    default CompletableFuture<Void> saveParamsAsync(String userId, IntentKey key, Map<String, Object> params) {
        return CompletableFuture.runAsync(() -> saveParams(userId, key, params));
    }

    Map<IntentKey, Map<String, Object>> loadParams(String userId);
    void deleteMessagesBySession(String sessionId);
    void clearMessagesByUserId(String userId);
    String getStorageType();
}
