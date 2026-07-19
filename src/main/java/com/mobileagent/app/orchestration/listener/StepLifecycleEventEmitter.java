package com.mobileagent.app.orchestration.listener;

import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.orchestration.StepResultSinkRegistry;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Sinks;

import java.util.HashSet;
import java.util.Set;

/**
 * 步骤生命周期 SSE 事件发射器 — 统一 COMPLETE/INTERRUPTED 事件格式。
 *
 * <h3>设计原则</h3>
 * <ul>
 *   <li>统一格式：L2 和 SKILL 步骤的生命周期事件格式完全一致</li>
 *   <li>intent 而非 domain：事件标识用具体 intent（如 WEALTH_RISK_ASSESSMENT），不用笼统 domain</li>
 *   <li>在状态变更点发射：conditionCheckNode 标记步骤 COMPLETED/INTERRUPTED 后立即调用，
 *       此时 CURRENT_STEP_INDEX 尚未推进，时序天然正确</li>
 * </ul>
 *
 * <h3>调用方</h3>
 * <ul>
 *   <li>OrchestrationCondition.checkAndRoute() — 步骤 COMPLETED/INTERRUPTED 时调用</li>
 * </ul>
 *
 * <h3>非本组件职责</h3>
 * <ul>
 *   <li>CHUNK 流式增量 — L2GraphTool + StreamingModelInterceptor</li>
 *   <li>ORCH_COMPLETE — OrchestrationAgent.extractFinalResult()</li>
 *   <li>sink 生命周期（register/unregister/tryEmitComplete）— OrchestrationAgent</li>
 * </ul>
 */
@Slf4j
@Component
public class StepLifecycleEventEmitter {

    private final StepResultSinkRegistry sinkRegistry;
    /** streamable SKILL 意图集合 — 这些意图用 streamingDone 替代 complete */
    private final Set<String> streamableIntents;

    public StepLifecycleEventEmitter(StepResultSinkRegistry sinkRegistry,
                                      SubGraphProperties subGraphProperties) {
        this.sinkRegistry = sinkRegistry;

        Set<String> streamable = new HashSet<>();
        if (subGraphProperties.getIntents() != null) {
            for (SubGraphProperties.SubGraphConfigProps props : subGraphProperties.getIntents()) {
                if ("SKILL".equals(props.getIntentType()) && props.isStreamable() && props.getName() != null) {
                    streamable.add(props.getName());
                }
            }
        }
        this.streamableIntents = streamable;
        log.info("[StepLifecycleEventEmitter] Initialized: streamableIntents={}", streamableIntents);
    }

    /**
     * 发射步骤 COMPLETE 事件。
     *
     * <p>SKILL streamable → streamingDone（流式 CHUNK 已由 StreamingModelInterceptor 推送）
     * <br>SKILL 非 streamable / L2 → complete(intent, summary)
     * <br>SKILL 完成后清空 currentStreamableIntent
     */
    public void emitStepComplete(String threadId, OrchestrationStep step, String summary) {
        Sinks.Many<StreamChunk> sink = sinkRegistry.getSink(threadId);
        if (sink == null) {
            log.warn("[StepLifecycleEventEmitter] No sink for threadId={}, skip COMPLETE event", threadId);
            return;
        }

        String stepIntent = step.getIntent() != null && !step.getIntent().isEmpty()
            ? step.getIntent() : "ORCHESTRATION";

        if (step.getStepType() == StepType.SKILL) {
            if (streamableIntents.contains(stepIntent)) {
                // streamable SKILL: 内容已通过 StreamingModelInterceptor 流式推送，COMPLETE 只是结束信号
                sink.tryEmitNext(StreamChunk.streamingDone(stepIntent));
                log.info("[StepLifecycleEventEmitter] SKILL SSE STREAMING_DONE: intent={}, stepId={}",
                    stepIntent, step.getStepId());
            } else {
                // 非 streamable SKILL: 无流式推送，COMPLETE 须携带客户可见内容
                // summary 来自 outputKey fallback（ReactAgent 的 AssistantMessage），是客户可见文本
                sink.tryEmitNext(StreamChunk.complete(stepIntent, summary));
                log.info("[StepLifecycleEventEmitter] SKILL SSE COMPLETE: intent={}, stepId={}, contentLen={}",
                    stepIntent, step.getStepId(), summary != null ? summary.length() : 0);
            }
            sinkRegistry.setCurrentStreamableIntent(null);
        } else if (step.getStepType() == StepType.L2) {
            // L2 步骤兜底 COMPLETE：当 L2GraphTool 未被调用时（如 ReactAgent 直接输出不调工具），
            // 由 lifecycle emitter 兜底发射 COMPLETE，确保前端始终收到步骤完成事件。
            // 当 L2GraphTool 已被调用时，OrchestrationCondition 会跳过此路径（避免双 COMPLETE）。
            sink.tryEmitNext(StreamChunk.complete(stepIntent, summary));
            log.info("[StepLifecycleEventEmitter] L2 SSE COMPLETE (lifecycle fallback): intent={}, stepId={}, contentLen={}",
                stepIntent, step.getStepId(), summary != null ? summary.length() : 0);
        }
    }

    /**
     * 发射步骤 INTERRUPTED 事件。
     * intent 用步骤的具体 intent（如 WEALTH_RISK_ASSESSMENT），不用 domain。
     */
    public void emitStepInterrupted(String threadId, OrchestrationStep step, String question) {
        Sinks.Many<StreamChunk> sink = sinkRegistry.getSink(threadId);
        if (sink == null) {
            log.warn("[StepLifecycleEventEmitter] No sink for threadId={}, skip INTERRUPTED event", threadId);
            return;
        }

        String stepIntent = step.getIntent() != null && !step.getIntent().isEmpty()
            ? step.getIntent() : "ORCHESTRATION";
        sink.tryEmitNext(StreamChunk.interrupted(stepIntent, question != null ? question : ""));
        log.info("[StepLifecycleEventEmitter] SSE INTERRUPTED: intent={}, stepId={}, question={}",
            stepIntent, step.getStepId(), question);
    }
}
