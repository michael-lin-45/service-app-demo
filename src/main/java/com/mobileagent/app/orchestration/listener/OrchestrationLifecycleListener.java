package com.mobileagent.app.orchestration.listener;

import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 编排图生命周期监听器 — 可观测性（logging only）。
 *
 * <p>SSE 生命周期事件发射已迁移到 {@link StepLifecycleEventEmitter}，
 * 由 OrchestrationCondition.checkAndRoute() 在步骤状态变更时直接调用。
 * 本监听器仅保留 logging，用于图执行流程的可观测性。
 */
@Slf4j
@Component
public class OrchestrationLifecycleListener implements GraphLifecycleListener {

    @Override
    public void before(String nodeId, Map<String, Object> state, RunnableConfig config, Long timestamp) {
        log.info("[LifecycleListener] BEFORE node={} step={} threadId={}",
            nodeId,
            state.getOrDefault(OrchestrationStateKeys.CURRENT_STEP_INDEX, "?"),
            config.threadId().orElse("unknown"));
    }

    @Override
    public void after(String nodeId, Map<String, Object> state, RunnableConfig config, Long timestamp) {
        log.info("[LifecycleListener] AFTER node={} status={} threadId={}",
            nodeId,
            state.getOrDefault(OrchestrationStateKeys.STEP_STATUS, "UNKNOWN"),
            config.threadId().orElse("unknown"));
    }

    @Override
    public void onError(String nodeId, Map<String, Object> state, Throwable error, RunnableConfig config) {
        log.error("[LifecycleListener] ERROR node={} error={}", nodeId, error.getMessage(), error);
    }

    @Override
    public void onComplete(String nodeId, Map<String, Object> state, RunnableConfig config) {
        log.info("[LifecycleListener] COMPLETE node={}", nodeId);
    }
}
