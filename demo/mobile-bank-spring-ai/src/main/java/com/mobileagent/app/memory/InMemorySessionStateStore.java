package com.mobileagent.app.memory;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.mobileagent.app.memory.model.DomainState;
import com.mobileagent.app.memory.model.SessionState;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * InMemory 会话状态存储 — memory.storage.hot=IN_MEMORY（默认）
 *
 * <p>所有会话状态存储在 JVM 内存 ConcurrentHashMap 中。
 * 进程重启后状态丢失，适用于单实例开发环境。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "memory.storage.hot", havingValue = "IN_MEMORY", matchIfMissing = true)
public class InMemorySessionStateStore implements SessionStateStore {

    private final ConcurrentHashMap<String, SessionState> store = new ConcurrentHashMap<>();

    // ==================== graphThreadId ====================

    @Override
    public String getGraphThreadId(String sessionId) {
        SessionState state = getOrExpired(sessionId);
        return state != null ? state.getGraphThreadId() : null;
    }

    @Override
    public void saveGraphThreadId(String sessionId, String graphThreadId) {
        SessionState state = store.computeIfAbsent(sessionId, k -> new SessionState());
        state.setGraphThreadId(graphThreadId);
        state.setLastActiveTime(System.currentTimeMillis());
    }

    @Override
    public void removeGraphThreadId(String sessionId) {
        SessionState state = store.get(sessionId);
        if (state != null) {
            state.setGraphThreadId(null);
        }
    }

    // ==================== DomainState ====================

    @Override
    public DomainState getDomainState(String sessionId, String stateKey) {
        SessionState state = getOrExpired(sessionId);
        if (state == null) return null;
        String domain = domainKeyFromStateKey(stateKey);
        return state.getDomainStates().get(domain);
    }

    @Override
    public void updateDomainState(String sessionId, String stateKey, Consumer<DomainState> modifier) {
        SessionState state = store.computeIfAbsent(sessionId, k -> new SessionState());
        String domain = domainKeyFromStateKey(stateKey);
        DomainState ds = state.getDomainStates().computeIfAbsent(domain, DomainState::new);
        modifier.accept(ds);
        state.setLastActiveTime(System.currentTimeMillis());
    }

    // ==================== lastDomain ====================

    @Override
    public void setLastDomain(String sessionId, String domain, long expireAt) {
        SessionState state = store.computeIfAbsent(sessionId, k -> new SessionState());
        state.setLastDomain(domain);
        state.setLastDomainExpireAt(expireAt);
        state.setLastActiveTime(System.currentTimeMillis());
    }

    @Override
    public String getLastDomain(String sessionId) {
        SessionState state = getOrExpired(sessionId);
        return state != null ? state.getEffectiveLastDomain() : null;
    }

    @Override
    public void clearLastDomain(String sessionId) {
        SessionState state = store.get(sessionId);
        if (state != null) {
            state.setLastDomain(null);
            state.setLastDomainExpireAt(null);
        }
    }

    // ==================== 会话级操作 ====================

    @Override
    public void touchSession(String sessionId) {
        SessionState state = store.get(sessionId);
        if (state != null) {
            state.setLastActiveTime(System.currentTimeMillis());
        }
    }

    @Override
    public void clearSession(String sessionId) {
        store.remove(sessionId);
    }

    @Override
    public String getPreferredLocale(String sessionId) {
        SessionState state = store.get(sessionId);
        return state == null ? null : state.getPreferredLocale();
    }

    @Override
    public void setPreferredLocale(String sessionId, String locale) {
        SessionState state = store.computeIfAbsent(sessionId, key -> new SessionState());
        state.setPreferredLocale(locale);
        state.setLastActiveTime(System.currentTimeMillis());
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
            log.debug("[InMemorySessionStateStore] Failed to read graph state: {}", e.getMessage());
        }
        return null;
    }

    // ==================== internal ====================

    private SessionState getOrExpired(String sessionId) {
        SessionState state = store.get(sessionId);
        if (state == null) return null;
        if (state.isExpired()) {
            store.remove(sessionId);
            return null;
        }
        return state;
    }

    /**
     * 从 stateKey 提取 domain 名
     * 规则：getStateKey() 返回 "_"+domainKey.toLowerCase()+"State"（如 "_transferState"），
     * 提取 domain 部分需去掉前缀 "_" 和后缀 "State"，然后大写。
     */
    static String domainKeyFromStateKey(String stateKey) {
        if (stateKey.startsWith("_") && stateKey.endsWith("State")) {
            return stateKey.substring(1, stateKey.length() - 5).toUpperCase();
        }
        return stateKey;
    }
}
