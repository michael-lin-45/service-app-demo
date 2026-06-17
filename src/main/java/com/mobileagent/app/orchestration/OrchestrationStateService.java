package com.mobileagent.app.orchestration;

import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 编排状态管理服务 — Phase 1: ConcurrentHashMap in-memory
 * 管理OrchestrationState（编排层外部视图，非OverAllState）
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

    public void cancel(String sessionId, OrchestrationState state) {
        state.setStatus(OrchestrationStatus.CANCELLED);
        store.put(sessionId, state);
    }

    public void enqueuePendingInput(String sessionId, String userInput) {
        OrchestrationState state = store.get(sessionId);
        if (state != null) {
            state.getPendingInputs().add(userInput);
        }
    }

    public String dequeuePendingInput(String sessionId) {
        OrchestrationState state = store.get(sessionId);
        if (state != null && !state.getPendingInputs().isEmpty()) {
            return state.getPendingInputs().remove(0);
        }
        return null;
    }

    public boolean casTransition(String sessionId, OrchestrationState state,
                                  OrchestrationStatus expected, OrchestrationStatus target) {
        if (state.getStatus() == expected) {
            state.setStatus(target);
            store.put(sessionId, state);
            return true;
        }
        return false;
    }

    public void remove(String sessionId) {
        store.remove(sessionId);
    }

    /**
     * 编排状态 — OverAllState的外部视图
     * OverAllState是唯一真源，此对象用于handle()等外部API判断路由
     */
    @Data
    public static class OrchestrationState {
        private OrchestrationStatus status = OrchestrationStatus.PLANNING;
        private List<OrchestrationStep> steps = new ArrayList<>();
        private int currentStepIndex = 0;
        private Map<Integer, StepResult> stepResults = new LinkedHashMap<>();
        private String waitingQuestion;
        private int waitingForStepIndex = -1;
        private String originalRequest;
        private String latestUserInput;
        private String graphThreadId; // 编排图的threadId，用于resume

        // Phase 2A: stepId → threadId 映射
        private Map<String, String> l2StepThreadMap = new LinkedHashMap<>();
        private String waitingStepId;

        // Phase 2D: 条件性回答自动恢复信号
        private String autoResumeStepId;
        private String autoResumeAnswer;

        // Observability fields (synced from OverAllState)
        private String currentAction = "";
        private String nextAction = "";
        private String agentPhase = "";
        private String agentName = "";

        // Pending input queue (for EXECUTING state interruptions)
        private LinkedList<String> pendingInputs = new LinkedList<>();

        // Expiry
        private long lastActiveTime = System.currentTimeMillis();
        private static final long EXPIRY_MS = 5 * 60 * 1000; // 5 minutes

        public boolean isExpired() {
            return System.currentTimeMillis() - lastActiveTime > EXPIRY_MS;
        }
    }

    @Data
    public static class StepResult {
        private final String content;
        private final String status; // COMPLETED / INTERRUPTED / FAILED
        private final String question; // for INTERRUPTED

        public static StepResult completed(String content) {
            return new StepResult(content, "COMPLETED", null);
        }
        public static StepResult interrupted(String question) {
            return new StepResult(null, "INTERRUPTED", question);
        }
        public static StepResult failed(String error) {
            return new StepResult(error, "FAILED", null);
        }
    }
}
