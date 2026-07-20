package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 编排状态管理服务 — Phase 1: ConcurrentHashMap in-memory
 * 管理OrchestrationState（编排层外部视图，非OverAllState）
 *
 * <p>ORCH_STATUS 的唯一真源是图状态 OverAllState，此服务只管理 graphThreadId 映射和过期。
 * 读取 ORCH_STATUS 请使用 {@link OrchestrationState#readOrchStatus(CompiledGraph)}。
 */
@Slf4j
@Component
public class OrchestrationStateService {

    private final ConcurrentHashMap<String, OrchestrationState> store = new ConcurrentHashMap<>();

    public OrchestrationState get(String sessionId) {
        return store.get(sessionId);
    }

    public OrchestrationState getOrCheckExpired(String sessionId) {
        OrchestrationState state = store.get(sessionId);
        if (state == null) return null;
        // Check expiry (5 minutes)
        if (state.isExpired()) {
            store.remove(sessionId);
            return null;
        }
        return state;
    }

    public void saveState(String sessionId, OrchestrationState state) {
        state.setLastActiveTime(System.currentTimeMillis());
        store.put(sessionId, state);
    }

    /**
     * 编排状态 — OverAllState的外部视图
     * OverAllState是唯一真源（ORCH_STATUS），此对象仅保留 graphThreadId（定位图）和 lastActiveTime（过期）。
     */
    @Data
    public static class OrchestrationState {
        private String graphThreadId; // 编排图的threadId，用于resume

        // Expiry
        private long lastActiveTime = System.currentTimeMillis();
        private static final long EXPIRY_MS = 5 * 60 * 1000; // 5 minutes

        public boolean isExpired() {
            return System.currentTimeMillis() - lastActiveTime > EXPIRY_MS;
        }

        /**
         * Read ORCH_STATUS from graph state (single source of truth).
         * Returns null if no graph state found.
         */
        public String readOrchStatus(CompiledGraph orchestrationGraph) {
            if (orchestrationGraph == null || graphThreadId == null || graphThreadId.isEmpty()) {
                return null;
            }
            try {
                RunnableConfig config = RunnableConfig.builder().threadId(graphThreadId).build();
                var snapshot = orchestrationGraph.getState(config);
                if (snapshot != null && snapshot.state() != null) {
                    return snapshot.state().value(OrchestrationStateKeys.ORCH_STATUS, "");
                }
            } catch (Exception e) {
                log.debug("[OrchestrationState] Failed to read graph state: {}", e.getMessage());
            }
            return null;
        }
    }
}
