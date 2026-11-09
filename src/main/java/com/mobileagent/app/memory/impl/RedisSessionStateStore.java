package com.mobileagent.app.memory.impl;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.memory.SessionStateStore;
import com.mobileagent.app.memory.model.DomainState;
import com.mobileagent.app.memory.model.SessionState;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Redis 会话状态存储 — memory.storage.hot=REDIS
 *
 * <p>会话状态持久化到 Redis，进程重启后可恢复。L1 本地缓存减少 Redis 读取。
 * <ul>
 *   <li>写入：先更新 localCache，再 persistToRedis</li>
 *   <li>读取：先查 localCache（未过期），miss 则 loadFromRedis</li>
 *   <li>Redis key: {@code session-state:{sessionId}}，TTL 24h（对齐 CheckpointSaver）</li>
 * </ul>
 *
 * <p>Redis 持久化失败不阻断业务 — L1 缓存仍可用。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "memory.storage.hot", havingValue = "REDIS")
public class RedisSessionStateStore implements SessionStateStore {

    private static final String KEY_PREFIX = "session-state:";
    private static final long TTL_HOURS = 24; // 对齐 CheckpointSaver

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    /** L1 本地缓存（减少 Redis 读取），过期时间 5min（与 SessionState.EXPIRY_MS 对齐） */
    private final ConcurrentHashMap<String, SessionState> localCache = new ConcurrentHashMap<>();

    public RedisSessionStateStore(RedisConnectionFactory connectionFactory, ObjectMapper objectMapper) {
        this.redisTemplate = new StringRedisTemplate();
        this.redisTemplate.setConnectionFactory(connectionFactory);
        this.redisTemplate.afterPropertiesSet();
        this.objectMapper = objectMapper;
        log.info("[RedisSessionStateStore] Initialized with Redis backend, TTL={}h", TTL_HOURS);
    }

    // ==================== graphThreadId ====================

    @Override
    public String getGraphThreadId(String sessionId) {
        SessionState state = getOrCreate(sessionId);
        return state != null ? state.getGraphThreadId() : null;
    }

    @Override
    public void saveGraphThreadId(String sessionId, String graphThreadId) {
        SessionState state = getOrCreate(sessionId);
        state.setGraphThreadId(graphThreadId);
        state.setLastActiveTime(System.currentTimeMillis());
        localCache.put(sessionId, state);
        persistToRedis(sessionId, state);
    }

    @Override
    public void removeGraphThreadId(String sessionId) {
        SessionState state = getOrCreate(sessionId);
        state.setGraphThreadId(null);
        localCache.put(sessionId, state);
        persistToRedis(sessionId, state);
    }

    // ==================== DomainState ====================

    @Override
    public DomainState getDomainState(String sessionId, String stateKey) {
        SessionState state = getOrCreate(sessionId);
        if (state.isExpired()) {
            localCache.remove(sessionId);
            return null;
        }
        String domain = domainKeyFromStateKey(stateKey);
        return state.getDomainStates().get(domain);
    }

    @Override
    public void updateDomainState(String sessionId, String stateKey, Consumer<DomainState> modifier) {
        SessionState state = getOrCreate(sessionId);
        String domain = domainKeyFromStateKey(stateKey);
        DomainState ds = state.getDomainStates().computeIfAbsent(domain, DomainState::new);
        modifier.accept(ds);
        state.setLastActiveTime(System.currentTimeMillis());
        localCache.put(sessionId, state);
        persistToRedis(sessionId, state);
    }

    // ==================== lastDomain ====================

    @Override
    public void setLastDomain(String sessionId, String domain, long expireAt) {
        SessionState state = getOrCreate(sessionId);
        state.setLastDomain(domain);
        state.setLastDomainExpireAt(expireAt);
        state.setLastActiveTime(System.currentTimeMillis());
        localCache.put(sessionId, state);
        persistToRedis(sessionId, state);
    }

    @Override
    public String getLastDomain(String sessionId) {
        SessionState state = getOrCreate(sessionId);
        if (state.isExpired()) {
            localCache.remove(sessionId);
            return null;
        }
        return state.getEffectiveLastDomain();
    }

    @Override
    public String getPreferredLocale(String sessionId) {
        SessionState state = getOrCreate(sessionId);
        return state == null ? null : state.getPreferredLocale();
    }

    @Override
    public void setPreferredLocale(String sessionId, String locale) {
        SessionState state = getOrCreate(sessionId);
        state.setPreferredLocale(locale);
        state.setLastActiveTime(System.currentTimeMillis());
        localCache.put(sessionId, state);
        persistToRedis(sessionId, state);
    }

    @Override
    public void clearLastDomain(String sessionId) {
        SessionState state = getOrCreate(sessionId);
        state.setLastDomain(null);
        state.setLastDomainExpireAt(null);
        localCache.put(sessionId, state);
        persistToRedis(sessionId, state);
    }

    // ==================== 会话级操作 ====================

    @Override
    public void touchSession(String sessionId) {
        SessionState state = localCache.get(sessionId);
        if (state != null) {
            state.setLastActiveTime(System.currentTimeMillis());
            // touch 不写 Redis — 仅刷新 L1 缓存活跃时间，下次写入时一起持久化
        }
    }

    @Override
    public void clearSession(String sessionId) {
        localCache.remove(sessionId);
        redisTemplate.delete(KEY_PREFIX + sessionId);
    }

    // ==================== ORCH_STATUS ====================

    @Override
    public String readOrchStatus(String graphThreadId, CompiledGraph orchestrationGraph) {
        if (graphThreadId == null || orchestrationGraph == null) return null;
        try {
            RunnableConfig config = RunnableConfig.builder().threadId(graphThreadId).build();
            var snapshot = orchestrationGraph.getState(config);
            if (snapshot != null && snapshot.state() != null) {
                return snapshot.state().value(OrchestrationStateKeys.ORCH_STATUS, "");
            }
        } catch (Exception e) {
            log.debug("[RedisSessionStateStore] Failed to read graph state: {}", e.getMessage());
        }
        return null;
    }

    // ==================== internal ====================

    private SessionState getOrCreate(String sessionId) {
        SessionState cached = localCache.get(sessionId);
        if (cached != null && !cached.isExpired()) return cached;
        localCache.remove(sessionId);

        SessionState fromRedis = loadFromRedis(sessionId);
        if (fromRedis != null) {
            localCache.put(sessionId, fromRedis);
            return fromRedis;
        }
        return new SessionState();
    }

    private void persistToRedis(String sessionId, SessionState state) {
        try {
            String json = objectMapper.writeValueAsString(state);
            redisTemplate.opsForValue().set(KEY_PREFIX + sessionId, json, TTL_HOURS, TimeUnit.HOURS);
        } catch (Exception e) {
            log.warn("[RedisSessionStateStore] persist failed for session={}, falling back to L1 cache: {}", sessionId, e.getMessage());
            // 不阻断业务 — L1 缓存仍可用
        }
    }

    private SessionState loadFromRedis(String sessionId) {
        try {
            String json = redisTemplate.opsForValue().get(KEY_PREFIX + sessionId);
            if (json != null) {
                return objectMapper.readValue(json, SessionState.class);
            }
        } catch (Exception e) {
            log.warn("[RedisSessionStateStore] load failed for session={}, starting fresh: {}", sessionId, e.getMessage());
        }
        return null;
    }

    private static String domainKeyFromStateKey(String stateKey) {
        if (stateKey.startsWith("_") && stateKey.endsWith("State")) {
            return stateKey.substring(1, stateKey.length() - 5).toUpperCase();
        }
        return stateKey;
    }
}
