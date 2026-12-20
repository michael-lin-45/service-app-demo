package com.mobilebank.memory.session;

import com.mobilebank.memory.compress.MessageCompressionStrategy;
import com.mobilebank.memory.compress.NoOpCompressionStrategy;
import com.mobilebank.memory.config.MemoryProperties;
import com.mobilebank.memory.message.MemoryRecord;
import com.mobilebank.memory.MemoryStoreService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class MemorySessionManager<S extends SessionStateInterface> {

    private static final Logger log = LoggerFactory.getLogger(MemorySessionManager.class);

    private final ConcurrentHashMap<String, S> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> userActiveSession = new ConcurrentHashMap<>();

    private final MemoryStoreService storeService;
    private final MemoryProperties properties;
    private final MessageCompressionStrategy defaultCompressionStrategy;
    private final SessionStateProvider<S> sessionStateProvider;

    private final ScheduledExecutorService sessionCleaner = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "session-cleaner");
        t.setDaemon(true);
        return t;
    });

    public MemorySessionManager(MemoryStoreService storeService, MemoryProperties properties) {
        this(storeService, properties, new NoOpCompressionStrategy(), sessionId -> {
            @SuppressWarnings("unchecked") S instance = (S) new MemorySessionState(sessionId);
            return instance;
        });
    }

    public MemorySessionManager(MemoryStoreService storeService, MemoryProperties properties,
                               MessageCompressionStrategy compressionStrategy) {
        this(storeService, properties, compressionStrategy, sessionId -> {
            @SuppressWarnings("unchecked") S instance = (S) new MemorySessionState(sessionId);
            return instance;
        });
    }

    public MemorySessionManager(MemoryStoreService storeService, MemoryProperties properties,
                               MessageCompressionStrategy compressionStrategy,
                               SessionStateProvider<S> sessionStateProvider) {
        this.storeService = storeService;
        this.properties = properties;
        this.defaultCompressionStrategy = compressionStrategy;
        this.sessionStateProvider = sessionStateProvider;
        startSessionCleaner();
        log.info("[MemorySessionManager] initialized with compressionStrategy={}, provider={}",
                compressionStrategy.getClass().getSimpleName(),
                sessionStateProvider.getClass().getSimpleName());
    }

    private void startSessionCleaner() {
        long evictIntervalMs = properties.getSession().getEvictIntervalMs();
        sessionCleaner.scheduleAtFixedRate(() -> {
            long now = System.currentTimeMillis();
            long idleThreshold = properties.getSession().getIdleThresholdMs();
            int initialSize = sessions.size();
            sessions.entrySet().removeIf(entry -> {
                S state = entry.getValue();
                boolean shouldEvict = now - state.getLastAccessTime() > idleThreshold;
                if (shouldEvict) {
                    String userId = state.getUserId();
                    if (userId != null) { userActiveSession.remove(userId); }
                    log.debug("[MemorySessionManager] evicting stale session: {}", entry.getKey());
                }
                return shouldEvict;
            });
            int cleanedCount = initialSize - sessions.size();
            if (cleanedCount > 0) {
                log.info("[MemorySessionManager] cleaned {} stale sessions, remaining: {}", cleanedCount, sessions.size());
            }
        }, 0, evictIntervalMs, TimeUnit.MILLISECONDS);
        log.info("[MemorySessionManager] session cleaner started, interval={}ms, idleThreshold={}ms",
                evictIntervalMs, properties.getSession().getIdleThresholdMs());
    }

    public void shutdown() {
        sessionCleaner.shutdown();
        try {
            if (!sessionCleaner.awaitTermination(5, TimeUnit.SECONDS)) { sessionCleaner.shutdownNow(); }
        } catch (InterruptedException e) {
            sessionCleaner.shutdownNow();
            Thread.currentThread().interrupt();
        }
        log.info("[MemorySessionManager] shutdown completed");
    }

    public S getOrCreateSession(String sessionId) {
        return sessions.computeIfAbsent(sessionId, id -> {
            log.info("[MemorySessionManager] create new session: {}", id);
            return createSessionInstance(id);
        });
    }

    protected S createSessionInstance(String sessionId) {
        S instance = sessionStateProvider.create(sessionId);
        if (instance.getCompressionStrategy() == null) {
            instance.setCompressionStrategy(defaultCompressionStrategy);
        }
        instance.setMaxContextChars(properties.getSession().getMaxContextChars());
        return instance;
    }

    public S getSession(String sessionId) {
        S state = sessions.get(sessionId);
        if (state != null) { state.touch(); }
        return state;
    }

    public void bindUserId(String sessionId, String userId) {
        S state = sessions.get(sessionId);
        if (state != null) {
            synchronized (state) {
                state.setUserId(userId);
                userActiveSession.put(userId, sessionId);
                loadHistory(state, userId);
            }
            log.info("[MemorySessionManager] bindUserId: sessionId={}, userId={}", sessionId, userId);
        }
    }

    public void bindUserId(String sessionId, String userId, MessageCompressionStrategy compressionStrategy) {
        S state = sessions.get(sessionId);
        if (state != null) {
            synchronized (state) {
                state.setUserId(userId);
                if (compressionStrategy != null) { state.setCompressionStrategy(compressionStrategy); }
                userActiveSession.put(userId, sessionId);
                loadHistory(state, userId);
            }
            log.info("[MemorySessionManager] bindUserId: sessionId={}, userId={}, compressionStrategy={}",
                    sessionId, userId, compressionStrategy != null ? compressionStrategy.getClass().getSimpleName() : "null");
        }
    }

    /**
     * 加载历史消息 — hot 优先，hot 为空时 cold→hot fallback
     *
     * 流程:
     * 1. 从 hot 加载当前 session 的消息
     * 2. 如果 hot 为空 且 cold 有持久化能力 → 从 cold 加载并 promote 到 hot
     * 3. 加载 params（hot）
     * 4. rebuildAfterLoad
     */
    protected void loadHistory(S state, String userId) {
        // Step 1: 从 hot 加载
        List<MemoryRecord> history = storeService.loadRecentRecordsBySessionId(state.getSessionId(), state.getMaxQueueSize());

        // Step 2: cold→hot fallback — hot 为空时从冷存储恢复
        if (history.isEmpty() && userId != null && storeService.isColdStoragePersistent()) {
            List<MemoryRecord> archived = storeService.loadArchivedRecordsBySessionId(state.getSessionId(), state.getMaxQueueSize());
            if (!archived.isEmpty()) {
                log.info("[MemorySessionManager] cold→hot fallback: promoting {} archived records for sessionId={}",
                        archived.size(), state.getSessionId());
                // promote: 写入 hot 并加入 messageQueue
                for (MemoryRecord record : archived) {
                    storeService.saveToHotOnlySync(state, record.getMsgType(), record.getContent(),
                            record.getAgentLevel(), record.getDomain(), record.getAgent(), record.getAgentId());
                }
                history = archived;
            }
        }

        state.getMessageQueue().clear();
        state.getMessageQueue().addAll(history);
        state.setParams(storeService.loadParams(userId));
        state.setMaxContextChars(properties.getSession().getMaxContextChars());
        state.rebuildAfterLoad();
        log.debug("[MemorySessionManager] loaded {} messages for sessionId: {}", history.size(), state.getSessionId());
    }

    public void updateSession(String sessionId, java.util.function.Consumer<S> updater) {
        S state = sessions.get(sessionId);
        if (state != null) {
            synchronized (state) { updater.accept(state); }
        }
    }

    public int getSessionCount() { return sessions.size(); }
    protected MemoryProperties getProperties() { return properties; }
}
