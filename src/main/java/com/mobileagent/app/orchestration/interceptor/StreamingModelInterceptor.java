package com.mobileagent.app.orchestration.interceptor;

import com.alibaba.cloud.ai.graph.agent.interceptor.ModelCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelInterceptor;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.orchestration.StepResultSinkRegistry;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 统一流式模型拦截器 — 将 ReactAgent 的模型输出推送到 SSE 通道
 *
 * <h3>两种模式</h3>
 * <ul>
 *   <li>{@link StreamingMode#SKILL} — streamable SKILL agent 的最终文本输出。
 *       过滤 tool-call 轮次（只推非 tool-call 的 AssistantMessage），
 *       推送 {@link StreamChunk#chunk} (CHUNK 类型)，
 *       不自动推 done（由 OrchestrationLifecycleListener 推 streamingDone）。</li>
 *   <li>{@link StreamingMode#THINK} — PlannerAgent 的 LLM 思考过程。
 *       无 tool-call 过滤（PlannerAgent 无工具），
 *       推送 {@link StreamChunk#think} (THINK 类型)，
 *       模型调用完成后自动推 thinkingDone（单轮，无 ReactAgent 循环）。</li>
 * </ul>
 *
 * <h3>Intent 来源</h3>
 * <p>intent 从 {@link ModelRequest#getContext()}（即 state.data()）派生，无共享可变状态：
 * <ul>
 *   <li>SKILL: 读取 orch_currentStepIndex + orch_steps，定位当前步骤，
 *       校验 StepType=SKILL 且 intent 在 streamableIntents 集合中，返回步骤 intent；
 *       非 streamable SKILL 或步骤已完成时返回 null 跳过推送。</li>
 *   <li>THINK: 常量 "PLANNING"</li>
 * </ul>
 *
 * <h3>Sink 定位</h3>
 * <p>从 {@link ModelRequest#getContext()} 读取 _graphThreadId，
 * 通过 {@link StepResultSinkRegistry#getSink(String)} 精确定位 sink，
 * 不再依赖 getAnyActiveSink() 的"任意活跃 sink"启发式。</p>
 *
 * <h3>替代关系</h3>
 * <p>本类替代 {@code SkillStreamingInterceptor}，统一 SKILL 和 THINK 两种流式输出场景。</p>
 */
@Slf4j
public class StreamingModelInterceptor extends ModelInterceptor {

    private final StepResultSinkRegistry sinkRegistry;
    private final StreamingMode mode;
    /** streamable SKILL 意图集合 — 仅这些意图的 SKILL 步骤会推送流式 CHUNK */
    private final Set<String> streamableIntents;
    /**
     * SKILL 模式下，跟踪当前 ReactAgent 循环中是否已见过 tool-call。
     * 如果已见过 tool-call，则后续的非 tool-call 文本是最终回答（应推送）；
     * 如果没见过 tool-call，则是工具调用前的推理文本（不应推送给用户）。
     */
    private boolean hasSeenToolCallInCurrentLoop = false;

    public StreamingModelInterceptor(StepResultSinkRegistry sinkRegistry,
                                        StreamingMode mode,
                                        Set<String> streamableIntents) {
        this.sinkRegistry = sinkRegistry;
        this.mode = mode;
        this.streamableIntents = streamableIntents != null ? streamableIntents : Set.of();
    }

    @Override
    public String getName() {
        return "StreamingModelInterceptor[" + mode + "]";
    }

    @Override
    public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
        ModelResponse response = handler.call(request);

        String intent = resolveIntent(request);
        if (intent == null) {
            return response;  // SKILL 模式 + 无当前 streamable intent → 跳过
        }

        Object message = response.getMessage();

        if (message instanceof AssistantMessage am) {
            // 阻塞模型调用
            if (shouldStream(am)) {
                String text = am.getText();
                if (text != null && !text.isEmpty()) {
                    pushToSink(request, intent, text);
                }
            } else {
                log.debug("[{}] Skipping tool-call model output for intent={}", mode, intent);
            }
        } else if (message instanceof Flux<?> flux) {
            // 流式模型调用 — 包装 Flux，逐 chunk 推送
            @SuppressWarnings("unchecked")
            Flux<ChatResponse> chatResponseFlux = (Flux<ChatResponse>) flux;

            // SKILL 模式流式：需要检测是否有 toolCall，有则抑制推理文本
            // 流式 delta 无法逐 chunk 判断是否有 toolCall（toolCall 信息在流结束时才知道），
            // 所以 SKILL 模式下使用缓冲策略：先缓冲所有 delta，流结束后判断：
            //   - 如果最终有 toolCall → 丢弃整轮文本（推理文本）
            //   - 如果最终无 toolCall → 推送整轮文本（最终回答）
            if (mode == StreamingMode.SKILL) {
                StringBuilder buffer = new StringBuilder();
                boolean[] hadToolCall = {false};

                Flux<ChatResponse> wrappedFlux = chatResponseFlux
                    .doOnNext(chatResponse -> {
                        if (chatResponse.getResult() != null
                                && chatResponse.getResult().getOutput() != null) {
                            String delta = chatResponse.getResult().getOutput().getText();
                            if (delta != null && !delta.isEmpty()) {
                                buffer.append(delta);
                            }
                            // 检测 toolCall
                            if (chatResponse.getResult().getOutput().getToolCalls() != null
                                    && !chatResponse.getResult().getOutput().getToolCalls().isEmpty()) {
                                hadToolCall[0] = true;
                            }
                        }
                    })
                    .doOnComplete(() -> {
                        // 流结束：如果是最终回答（无 toolCall），推送缓冲的文本
                        if (!hadToolCall[0] && buffer.length() > 0) {
                            pushToSink(request, intent, buffer.toString());
                        } else if (hadToolCall[0]) {
                            hasSeenToolCallInCurrentLoop = true;
                            log.debug("[SKILL] Streaming round had toolCall, suppressing {} chars of reasoning text", buffer.length());
                        }
                    });

                return ModelResponse.of(wrappedFlux);
            }

            // THINK 模式流式：直接逐 chunk 推送（PlannerAgent 无工具，所有文本都是思考过程）
            Flux<ChatResponse> wrappedFlux = chatResponseFlux
                .doOnNext(chatResponse -> {
                    if (chatResponse.getResult() != null
                            && chatResponse.getResult().getOutput() != null) {
                        String delta = chatResponse.getResult().getOutput().getText();
                        if (delta != null && !delta.isEmpty()) {
                            pushToSink(request, intent, delta);
                        }
                    }
                });

            // THINK 模式：流式完成后推送 thinkingDone + streamingDone
            // 必须在 doOnComplete 里推，因为 wrappedFlux 返回后方法直接退出，
            // 末尾的 pushDoneToSink 不可达
            if (mode == StreamingMode.THINK) {
                wrappedFlux = wrappedFlux.doOnComplete(() -> {
                    log.info("[THINK] Streaming model call completed, pushing thinkingDone + streamingDone for intent={}", intent);
                    pushDoneToSink(request, intent);
                });
            }

            return ModelResponse.of(wrappedFlux);
        }

        // THINK 模式：模型调用完成后自动推 thinkingDone
        // 安全原因：PlannerAgent 无工具 → 单轮模型调用 → 无 ReactAgent 循环
        if (mode == StreamingMode.THINK) {
            log.info("[THINK] Model call completed, pushing thinkingDone + streamingDone for intent={}", intent);
            pushDoneToSink(request, intent);
        }

        return response;
    }

    /**
     * 解析当前 intent — 从 {@link ModelRequest#getContext()}（state.data()）派生。
     *
     * <p>THINK 模式：返回常量 "PLANNING"。
     * <p>SKILL 模式：读取 orch_currentStepIndex + orch_steps 定位当前步骤，
     * 校验 StepType=SKILL 且 intent 在 streamableIntents 中，返回步骤 intent；
     * 否则返回 null（跳过推送）。
     */
    private String resolveIntent(ModelRequest request) {
        if (mode == StreamingMode.THINK) {
            return "PLANNING";
        }
        // SKILL 模式：从 request.context（state.data()）读取当前步骤
        Map<String, Object> ctx = request.getContext();
        if (ctx == null) {
            return null;
        }
        Object idxObj = ctx.get(OrchestrationStateKeys.CURRENT_STEP_INDEX);
        if (!(idxObj instanceof Number)) {
            return null;
        }
        int currentStepIndex = ((Number) idxObj).intValue();
        Object stepsObj = ctx.getOrDefault(OrchestrationStateKeys.STEPS, List.of());
        if (!(stepsObj instanceof List<?> steps)) {
            return null;
        }
        if (currentStepIndex < 0 || currentStepIndex >= steps.size()) {
            return null;
        }
        Object stepObj = steps.get(currentStepIndex);
        OrchestrationStep step = StepFinder.cast(stepObj);
        if (step == null) {
            return null;
        }
        if (step.getStepType() != StepType.SKILL) {
            return null;
        }
        String intent = step.getIntent();
        if (intent == null || !streamableIntents.contains(intent)) {
            return null;
        }
        return intent;
    }

    /**
     * SKILL 模式：只推最终文本输出，不推工具调用前的推理文本。
     *
     * <p>ReactAgent 循环中模型调用可能有多轮：
     * <ol>
     *   <li>轮1：LLM 输出推理文字 + toolCall → 推理文字不推（用户不需要看分析过程）</li>
     *   <li>轮2：LLM 输出推理文字 + toolCall → 同上不推</li>
     *   <li>轮N：LLM 输出最终文本（无 toolCall）→ 推送（这是给用户的最终回答）</li>
     * </ol>
     *
     * <p>判断逻辑：
     * <ul>
     *   <li>THINK 模式：全部推送</li>
     *   <li>SKILL + 含 toolCalls：标记 hasSeenToolCall，不推送</li>
     *   <li>SKILL + 无 toolCalls + 已见过 toolCall：这是最终回答，推送</li>
     *   <li>SKILL + 无 toolCalls + 未见过 toolCall：这是首轮推理（无工具的纯对话），推送</li>
     * </ul>
     */
    private boolean shouldStream(AssistantMessage am) {
        if (mode == StreamingMode.THINK) {
            return true;
        }
        // SKILL 模式
        boolean hasToolCalls = am.getToolCalls() != null && !am.getToolCalls().isEmpty();
        if (hasToolCalls) {
            hasSeenToolCallInCurrentLoop = true;
            return false;  // tool-call 轮次本身不推
        }
        // 无 toolCalls：如果是纯对话（没调过工具）或最终回答（调过工具后的最后一轮），都推
        return true;
    }

    /**
     * 推送流式 chunk 到 SSE sink。
     * 从 {@link ModelRequest#getContext()} 读取 _graphThreadId，精确定位 sink。
     */
    private void pushToSink(ModelRequest request, String intent, String text) {
        Sinks.Many<StreamChunk> sink = getSinkForRequest(request);
        if (sink != null) {
            StreamChunk chunk = mode == StreamingMode.THINK
                ? StreamChunk.think(intent, text)
                : StreamChunk.chunk(intent, text);
            var emitResult = sink.tryEmitNext(chunk);
            log.trace("[{}] Pushed {} chars to SSE for intent={}, emitResult={}",
                mode, text.length(), intent, emitResult);
        } else {
            log.warn("[{}] No active sink for intent={}", mode, intent);
        }
    }

    /**
     * 推送 streamingDone 到 SSE sink。
     * 从 {@link ModelRequest#getContext()} 读取 _graphThreadId，精确定位 sink。
     */
    private void pushDoneToSink(ModelRequest request, String intent) {
        Sinks.Many<StreamChunk> sink = getSinkForRequest(request);
        if (sink != null) {
            // 与 SKILL/CHUNK 对齐：只推 streamingDone（COMPLETE），不推中间态 thinkingDone
            var emitResult = sink.tryEmitNext(StreamChunk.streamingDone(intent));
            log.info("[{}] Pushed STREAMING_DONE to SSE for intent={}, emitResult={}",
                mode, intent, emitResult);
        }
    }

    /** 从 request.context 读取 _graphThreadId，定位对应的 sink */
    private Sinks.Many<StreamChunk> getSinkForRequest(ModelRequest request) {
        Map<String, Object> ctx = request.getContext();
        if (ctx == null) {
            return null;
        }
        Object threadIdObj = ctx.get(OrchestrationStateKeys.GRAPH_THREAD_ID);
        if (threadIdObj == null) {
            return null;
        }
        String graphThreadId = threadIdObj.toString();
        return sinkRegistry.getSink(graphThreadId);
    }
}
