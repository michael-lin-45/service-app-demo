package com.mobilebank.memory;

import com.mobilebank.memory.config.LevelSavePolicy;
import com.mobilebank.memory.message.MessageType;
import com.mobilebank.memory.message.MemoryRecord;
import com.mobilebank.memory.session.SessionStateInterface;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * Memory 存储服务 — hot/cold 双存储 + LevelSavePolicy 驱动写入决策
 *
 * 写入路径:
 *   save() — 主入口，内部查 LevelSavePolicy 决定 hot-only 或 hot+cold
 *   saveToHotOnlySync() — 显式只写 hot（不查 policy）
 *   saveToHotAndCold() — 显式双写（不查 policy，由内部调用）
 *
 * 读取路径:
 *   loadRecentRecords/loadRecentRecordsBySessionId/loadRecordsByDomain — 读 hot
 *   loadArchivedRecords/loadArchivedRecordsByDomain/loadArchivedRecordsBySessionId — 读 cold
 *
 * Adapter 层只调 save()，不需要知道 hot/cold 的存在。
 * LevelSavePolicy 在 Memory-starter 内部闭环。
 */
@Service
public class MemoryStoreService {

    private static final Logger log = LoggerFactory.getLogger(MemoryStoreService.class);

    private static final int MAX_RETRY_COUNT = 3;
    private static final long RETRY_DELAY_MS = 500;

    private final MemoryRepository hotRepository;
    private final MemoryRepository coldRepository;
    private final Map<String, LevelSavePolicy> levelPolicies;
    private final boolean coldStoragePersistent;

    /**
     * @param hotRepository  热存储
     * @param coldRepository 冷存储
     * @param levelPolicies  LevelSavePolicy 映射 (agentLevel → policy)，由 MemoryAutoConfiguration 注入
     * @param coldStoragePersistent 冷存储是否有持久化能力（决定是否写 cold）
     */
    public MemoryStoreService(@Qualifier("hotRepository") MemoryRepository hotRepository,
                              @Qualifier("coldRepository") MemoryRepository coldRepository,
                              Map<String, LevelSavePolicy> levelPolicies,
                              boolean coldStoragePersistent) {
        this.hotRepository = hotRepository;
        this.coldRepository = coldRepository;
        this.levelPolicies = levelPolicies != null ? levelPolicies : Map.of();
        this.coldStoragePersistent = coldStoragePersistent;
        log.info("[MemoryStoreService] initialized with hot={}, cold={}, coldPersistent={}, levelPolicies={}",
                hotRepository.getStorageType(), coldRepository.getStorageType(),
                coldStoragePersistent, this.levelPolicies.keySet());
    }

    // ==================== 主写入入口 (Adapter 层调用) ====================

    /**
     * 智能写入 — 内部查 LevelSavePolicy 决定写 hot-only 还是 hot+cold
     *
     * 决策逻辑:
     * 1. 如果 coldStoragePersistent=false (InMemory, 无持久化意义) → 只写 hot
     * 2. 根据 agentLevel 查 LevelSavePolicy:
     *    - shouldSaveToHot(msgType) → 写 hot
     *    - shouldSaveToCold(msgType) 且 coldStoragePersistent → 写 cold
     * 3. 如果无匹配 policy → 默认写 hot-only
     *
     * Adapter 层不需要关心 hot/cold 的存在，只需调 save()。
     */
    public void save(SessionStateInterface state, String msgType, String content,
                     String agentLevel, String domain, String agent, String agentId) {
        if (!coldStoragePersistent) {
            // 冷存储无持久化能力，只写 hot
            saveToHotOnlySync(state, msgType, content, agentLevel, domain, agent, agentId);
            return;
        }

        // 查 LevelSavePolicy
        LevelSavePolicy policy = levelPolicies.get(agentLevel);
        if (policy == null) {
            policy = LevelSavePolicy.defaultPolicy();
        }

        MessageType messageType = parseMessageType(msgType);
        boolean saveHot = policy.shouldSaveToHot(messageType);
        boolean saveCold = policy.shouldSaveToCold(messageType);

        MemoryRecord record = null;
        if (saveHot) {
            saveToHotOnlySync(state, msgType, content, agentLevel, domain, agent, agentId);
        }
        if (saveCold && coldStoragePersistent) {
            // cold 写入需要 record，如果 hot 已创建则复用
            if (saveHot) {
                record = createRecord(state, msgType, content, agentLevel, domain, agent, agentId);
            } else {
                record = createRecord(state, msgType, content, agentLevel, domain, agent, agentId);
            }
            saveToColdWithRetry(record);
        }

        if (!saveHot && !saveCold) {
            log.debug("[MemoryStoreService] policy excludes msgType={} at agentLevel={}, skipping save", msgType, agentLevel);
        }
    }

    // ==================== 显式写入方法 (内部或特殊场景) ====================

    /**
     * 显式只写 hot — 不查 LevelSavePolicy
     * 适用于: cold 不可用、或明确只需要 hot 的场景
     */
    public void saveToHotOnlySync(SessionStateInterface state, String msgType, String content,
                                   String agentLevel, String domain, String agent, String agentId) {
        MemoryRecord record = createRecord(state, msgType, content, agentLevel, domain, agent, agentId);
        hotRepository.saveMessageSync(record);
        log.debug("[MemoryStoreService] saved to hot only sync: sessionId={}, msgType={}", state.getSessionId(), msgType);
    }

    /**
     * 显式双写 — 不查 LevelSavePolicy，直接写 hot + cold
     * 适用于: 内部补偿、强制归档等场景
     */
    public void saveToHotAndCold(SessionStateInterface state, String msgType, String content,
                                  String agentLevel, String domain, String agent, String agentId) {
        MemoryRecord record = createRecord(state, msgType, content, agentLevel, domain, agent, agentId);
        hotRepository.saveMessageSync(record);
        if (coldStoragePersistent) {
            saveToColdWithRetry(record);
        }
        log.debug("[MemoryStoreService] saved to hot+cold: sessionId={}, msgType={}", state.getSessionId(), msgType);
    }

    // ==================== Cold 读取路径 (Phase 3) ====================

    /**
     * 从冷存储加载最近消息 — 跨会话恢复、cold→hot fallback 用
     */
    public List<MemoryRecord> loadArchivedRecords(String userId, int limit) {
        return coldRepository.loadRecentMessages(userId, limit);
    }

    /**
     * 从冷存储按域加载消息
     */
    public List<MemoryRecord> loadArchivedRecordsByDomain(String userId, String domain, int limit) {
        return coldRepository.loadMessagesByDomain(userId, domain, limit);
    }

    /**
     * 从冷存储按会话加载消息
     */
    public List<MemoryRecord> loadArchivedRecordsBySessionId(String sessionId, int limit) {
        return coldRepository.loadMessagesBySessionId(sessionId, limit);
    }

    // ==================== Hot 读取路径 ====================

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

    // ==================== 删除/清理 ====================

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

    // ==================== 内部方法 ====================

    /**
     * Cold 写入 — 带重试 (3次, 递增延迟)
     * InMemory cold 不会失败；SQLite cold 可能瞬时失败（锁冲突），重试可覆盖。
     */
    private boolean saveToColdWithRetry(MemoryRecord record) {
        int retryCount = 0;
        Exception lastException = null;
        while (retryCount < MAX_RETRY_COUNT) {
            try {
                coldRepository.saveMessageSync(record);
                return true;
            } catch (Exception e) {
                lastException = e;
                retryCount++;
                log.warn("[MemoryStoreService] cold storage save attempt {} failed: {}", retryCount, e.getMessage());
                if (retryCount < MAX_RETRY_COUNT) {
                    try { Thread.sleep(RETRY_DELAY_MS * retryCount); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }
        }
        log.error("[MemoryStoreService] cold storage save failed after {} attempts: {}", MAX_RETRY_COUNT,
                lastException != null ? lastException.getMessage() : "unknown");
        return false;
    }

    private MemoryRecord createRecord(SessionStateInterface state, String msgType, String content,
                                       String agentLevel, String domain, String agent, String agentId) {
        MemoryRecord record = new MemoryRecord(msgType, content, agentLevel, domain, agent, agentId, LocalDateTime.now());
        record.setSessionId(state.getSessionId());
        record.setUserId(state.getUserId());
        return record;
    }

    private MessageType parseMessageType(String msgType) {
        if (msgType == null) return MessageType.AGENT;
        try {
            return MessageType.valueOf(msgType.toUpperCase());
        } catch (IllegalArgumentException e) {
            // 兼容字符串值: "user" → USER, "agent_summary" → AGENT_SUMMARY
            for (MessageType mt : MessageType.values()) {
                if (mt.getValue().equalsIgnoreCase(msgType)) {
                    return mt;
                }
            }
            return MessageType.AGENT;
        }
    }

    /** 冷存储是否有持久化能力 — 供外部查询 */
    public boolean isColdStoragePersistent() {
        return coldStoragePersistent;
    }
}
