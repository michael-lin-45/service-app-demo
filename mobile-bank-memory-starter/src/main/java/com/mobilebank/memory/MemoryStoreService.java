package com.mobilebank.memory;

import com.mobilebank.memory.compress.CompensationRecord;
import com.mobilebank.memory.message.MemoryRecord;
import com.mobilebank.memory.session.SessionStateInterface;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Service
public class MemoryStoreService {

    private static final Logger log = LoggerFactory.getLogger(MemoryStoreService.class);

    private static final int MAX_RETRY_COUNT = 3;
    private static final long RETRY_DELAY_MS = 500;
    private static final int MAX_COMPENSATION_RECORDS = 1000;
    private static final long COMPENSATION_TTL_HOURS = 24;
    private static final long COMPENSATION_CLEAN_INTERVAL_MINUTES = 60;

    private final MemoryRepository hotRepository;
    private final MemoryRepository coldRepository;
    private final ConcurrentHashMap<String, CompensationRecord> compensationRecords = new ConcurrentHashMap<>();
    private final ScheduledExecutorService compensationCleaner = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "compensation-cleaner");
        t.setDaemon(true);
        return t;
    });

    public MemoryStoreService(@Qualifier("hotRepository") MemoryRepository hotRepository,
                              @Qualifier("coldRepository") MemoryRepository coldRepository) {
        this.hotRepository = hotRepository;
        this.coldRepository = coldRepository;
        startCompensationCleaner();
        log.info("[MemoryStoreService] initialized with hot={}, cold={}",
                hotRepository.getStorageType(), coldRepository.getStorageType());
    }

    private void startCompensationCleaner() {
        compensationCleaner.scheduleAtFixedRate(() -> {
            try { cleanExpiredCompensationRecords(); } catch (Exception e) { log.error("[MemoryStoreService] compensation cleaner error", e); }
        }, COMPENSATION_CLEAN_INTERVAL_MINUTES, COMPENSATION_CLEAN_INTERVAL_MINUTES, TimeUnit.MINUTES);
        log.info("[MemoryStoreService] compensation cleaner started, interval={}min, ttl={}h, maxRecords={}",
                COMPENSATION_CLEAN_INTERVAL_MINUTES, COMPENSATION_TTL_HOURS, MAX_COMPENSATION_RECORDS);
    }

    private void cleanExpiredCompensationRecords() {
        if (compensationRecords.isEmpty()) { return; }
        LocalDateTime expiryThreshold = LocalDateTime.now().minusHours(COMPENSATION_TTL_HOURS);
        int initialSize = compensationRecords.size();
        Iterator<Map.Entry<String, CompensationRecord>> iterator = compensationRecords.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, CompensationRecord> entry = iterator.next();
            CompensationRecord record = entry.getValue();
            boolean expired = record.getCreateTime().isBefore(expiryThreshold);
            boolean maxRetriesExceeded = record.getRetryCount() >= MAX_RETRY_COUNT * 2;
            if (expired || maxRetriesExceeded) {
                iterator.remove();
                log.warn("[MemoryStoreService] removed expired compensation record: id={}, age={}h, retries={}",
                        entry.getKey(),
                        java.time.Duration.between(record.getCreateTime(), java.time.LocalDateTime.now()).toHours(),
                        record.getRetryCount());
            }
        }
        if (compensationRecords.size() > MAX_COMPENSATION_RECORDS) {
            List<Map.Entry<String, CompensationRecord>> sorted = compensationRecords.entrySet().stream()
                    .sorted((a, b) -> a.getValue().getCreateTime().compareTo(b.getValue().getCreateTime()))
                    .toList();
            int toRemove = compensationRecords.size() - MAX_COMPENSATION_RECORDS;
            for (int i = 0; i < toRemove; i++) { compensationRecords.remove(sorted.get(i).getKey()); }
            log.warn("[MemoryStoreService] trimmed compensation records from {} to {} (max exceeded)",
                    initialSize, MAX_COMPENSATION_RECORDS);
        }
        int cleaned = initialSize - compensationRecords.size();
        if (cleaned > 0) { log.info("[MemoryStoreService] cleaned {} compensation records, remaining: {}", cleaned, compensationRecords.size()); }
    }

    public void shutdown() {
        compensationCleaner.shutdown();
        try {
            if (!compensationCleaner.awaitTermination(5, TimeUnit.SECONDS)) { compensationCleaner.shutdownNow(); }
        } catch (InterruptedException e) {
            compensationCleaner.shutdownNow();
            Thread.currentThread().interrupt();
        }
        log.info("[MemoryStoreService] shutdown completed");
    }

    public void saveToHotAndCold(SessionStateInterface state, String msgType, String content,
                                  String agentLevel, String domain, String agent, String agentId) {
        MemoryRecord record = createRecord(state, msgType, content, agentLevel, domain, agent, agentId);
        boolean hotSaved = false;
        try { hotRepository.saveMessageAsync(record); hotSaved = true; } catch (Exception e) { log.error("[MemoryStoreService] hot storage save failed: {}", e.getMessage()); }
        boolean coldSaved = saveToColdWithRetry(record);
        if (!hotSaved || !coldSaved) {
            recordCompensation(record, "saveMessage");
            log.warn("[MemoryStoreService] save incomplete, record added to compensation: sessionId={}, msgType={}, hotSaved={}, coldSaved={}",
                    state.getSessionId(), msgType, hotSaved, coldSaved);
        }
        log.debug("[MemoryStoreService] saved to hot+cold: sessionId={}, msgType={}", state.getSessionId(), msgType);
    }

    public void saveToColdOnly(SessionStateInterface state, String msgType, String content,
                                String agentLevel, String domain, String agent, String agentId) {
        MemoryRecord record = createRecord(state, msgType, content, agentLevel, domain, agent, agentId);
        boolean coldSaved = saveToColdWithRetry(record);
        if (!coldSaved) {
            recordCompensation(record, "saveMessage");
            log.warn("[MemoryStoreService] cold storage save failed (cold only), record added to compensation: sessionId={}, msgType={}",
                    state.getSessionId(), msgType);
        }
        log.debug("[MemoryStoreService] saved to cold only: sessionId={}, msgType={}", state.getSessionId(), msgType);
    }

    public void saveToHotOnlySync(SessionStateInterface state, String msgType, String content,
                                   String agentLevel, String domain, String agent, String agentId) {
        MemoryRecord record = createRecord(state, msgType, content, agentLevel, domain, agent, agentId);
        hotRepository.saveMessageSync(record);
        log.debug("[MemoryStoreService] saved to hot only sync: sessionId={}, msgType={}", state.getSessionId(), msgType);
    }

    private boolean saveToColdWithRetry(MemoryRecord record) {
        int retryCount = 0;
        Exception lastException = null;
        while (retryCount < MAX_RETRY_COUNT) {
            try { coldRepository.saveMessageAsync(record); return true; }
            catch (Exception e) {
                lastException = e;
                retryCount++;
                log.warn("[MemoryStoreService] cold storage save attempt {} failed: {}", retryCount, e.getMessage());
                if (retryCount < MAX_RETRY_COUNT) {
                    try { TimeUnit.MILLISECONDS.sleep(RETRY_DELAY_MS * retryCount); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }
        }
        log.error("[MemoryStoreService] cold storage save failed after {} attempts: {}", MAX_RETRY_COUNT,
                lastException != null ? lastException.getMessage() : "unknown");
        return false;
    }

    private void recordCompensation(MemoryRecord record, String operationType) {
        if (compensationRecords.size() >= MAX_COMPENSATION_RECORDS) {
            cleanExpiredCompensationRecords();
            if (compensationRecords.size() >= MAX_COMPENSATION_RECORDS) {
                log.error("[MemoryStoreService] compensation records full ({}), dropping record: sessionId={}, msgType={}",
                        MAX_COMPENSATION_RECORDS, record.getSessionId(), record.getMsgType());
                return;
            }
        }
        String compensationId = UUID.randomUUID().toString();
        compensationRecords.put(compensationId, new CompensationRecord(compensationId, record, operationType));
        log.info("[MemoryStoreService] compensation record created: id={}, sessionId={}, operation={}",
                compensationId, record.getSessionId(), operationType);
    }

    public List<MemoryRecord> loadRecentRecords(String userId, int limit) {
        return hotRepository.loadRecentMessages(userId, limit);
    }

    public List<MemoryRecord> loadRecentRecordsBySessionId(String sessionId, int limit) {
        return hotRepository.loadMessagesBySessionId(sessionId, limit);
    }

    public List<MemoryRecord> loadRecordsByDomain(String userId, String domain, int limit) {
        return hotRepository.loadMessagesByDomain(userId, domain, limit);
    }

    public Map<IntentKey, Map<String, Object>> loadParams(String userId) {
        return hotRepository.loadParams(userId);
    }

    public void deleteMessagesBySession(String sessionId) {
        hotRepository.deleteMessagesBySession(sessionId);
        coldRepository.deleteMessagesBySession(sessionId);
        log.debug("[MemoryStoreService] deleted messages for session: {}", sessionId);
    }

    public void clearMessagesByUserId(String userId) {
        hotRepository.clearMessagesByUserId(userId);
        coldRepository.clearMessagesByUserId(userId);
        log.debug("[MemoryStoreService] cleared messages for userId: {}", userId);
    }

    private MemoryRecord createRecord(SessionStateInterface state, String msgType, String content,
                                       String agentLevel, String domain, String agent, String agentId) {
        MemoryRecord record = new MemoryRecord(msgType, content, agentLevel, domain, agent, agentId, LocalDateTime.now());
        record.setSessionId(state.getSessionId());
        record.setUserId(state.getUserId());
        return record;
    }
}
