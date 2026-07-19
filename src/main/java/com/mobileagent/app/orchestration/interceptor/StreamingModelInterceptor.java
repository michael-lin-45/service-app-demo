package com.mobileagent.app.orchestration.interceptor;

import com.alibaba.cloud.ai.graph.agent.interceptor.ModelCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelInterceptor;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.orchestration.StepResultSinkRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.function.Supplier;

/**
 * 统一流式模型拦截器 — 将 ReactAgent 的模型输出推送到 SSE 通道
 *
 * <h3>两种模式</h3>
 * <ul>
 *   <li>{@link StreamingMode#SKILL} — streamable SKILL agent 的最终文本输出。
 *       过滤 tool-call 轮次（只推非 tool-call 的 AssistantMessage），
 *       推送 {@link StreamChunk#chunk} (CHUNK 类型)，
 *       不自动推 done（由 OrchestrationCondition 推 streamingDone）。</li>
 *   <li>{@link StreamingMode#THINK} — PlannerAgent 的 LLM 思考过程。
 *       无 tool-call 过滤（PlannerAgent 无工具），
 *       推送 {@link StreamChunk#think} (THINK 类型)，
 *       模型调用完成后自动推 thinkingDone（单轮，无 ReactAgent 循环）。</li>
 * </ul>
 *
 * <h3>Intent 来源</h3>
 * <p>通过 {@link Supplier} 懒加载：
 * <ul>
 *   <li>SKILL: {@code currentStreamableIntent::get} — 由 StepPreparator 设置，OrchestrationCondition 清除</li>
 *   <li>THINK: {@code () -> "PLANNING"} — 常量</li>
 * </ul>
 *
 * <h3>替代关系</h3>
 * <p>本类替代 {@code SkillStreamingInterceptor}，统一 SKILL 和 THINK 两种流式输出场景。</p>
 */
@Slf4j
public class StreamingModelInterceptor extends ModelInterceptor {

    private final StepResultSinkRegistry sinkRegistry;
    private final StreamingMode mode;
    private final Supplier<String> intentSupplier;

    public StreamingModelInterceptor(StepResultSinkRegistry sinkRegistry,
                                      StreamingMode mode,
                                      Supplier<String> intentSupplier) {
        this.sinkRegistry = sinkRegistry;
        this.mode = mode;
        this.intentSupplier = intentSupplier;
    }

    @Override
    public String getName() {
        return "StreamingModelInterceptor[" + mode + "]";
    }

    @Override
    public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
        ModelResponse response = handler.call(request);

        String intent = intentSupplier.get();
        if (intent == null) {
            return response;  // SKILL 模式 + 无当前 streamable intent → 跳过
        }

        Object message = response.getMessage();

        if (message instanceof AssistantMessage am) {
            // 阻塞模型调用
            if (shouldStream(am)) {
                String text = am.getText();
                if (text != null && !text.isEmpty()) {
                    pushToSink(intent, text);
                }
            } else {
                log.debug("[{}] Skipping tool-call model output for intent={}", mode, intent);
            }
        } else if (message instanceof Flux<?> flux) {
            // 流式模型调用 — 包装 Flux，逐 chunk 推送
            @SuppressWarnings("unchecked")
            Flux<ChatResponse> chatResponseFlux = (Flux<ChatResponse>) flux;

            Flux<ChatResponse> wrappedFlux = chatResponseFlux
                .doOnNext(chatResponse -> {
                    if (chatResponse.getResult() != null
                            && chatResponse.getResult().getOutput() != null) {
                        String delta = chatResponse.getResult().getOutput().getText();
                        if (delta != null && !delta.isEmpty()) {
                            pushToSink(intent, delta);
                        }
                    }
                });

            // THINK 模式：流式完成后推送 thinkingDone + streamingDone
            // 必须在 doOnComplete 里推，因为 wrappedFlux 返回后方法直接退出，
            // 末尾的 pushDoneToSink 不可达
            if (mode == StreamingMode.THINK) {
                wrappedFlux = wrappedFlux.doOnComplete(() -> {
                    log.info("[THINK] Streaming model call completed, pushing thinkingDone + streamingDone for intent={}", intent);
                    pushDoneToSink(intent);
                });
            }

            return ModelResponse.of(wrappedFlux);
        }

        // THINK 模式：模型调用完成后自动推 thinkingDone
        // 安全原因：PlannerAgent 无工具 → 单轮模型调用 → 无 ReactAgent 循环
        if (mode == StreamingMode.THINK) {
            log.info("[THINK] Model call completed, pushing thinkingDone + streamingDone for intent={}", intent);
            pushDoneToSink(intent);
        }

        return response;
    }

    /** SKILL 模式：只推非 tool-call 的 AssistantMessage（最终文本输出）。THINK 模式：全部推送。 */
    private boolean shouldStream(AssistantMessage am) {
        if (mode == StreamingMode.THINK) {
            return true;
        }
        // SKILL 模式：过滤中间 tool-call 轮次
        return am.getToolCalls() == null || am.getToolCalls().isEmpty();
    }

    private void pushToSink(String intent, String text) {
        Sinks.Many<StreamChunk> sink = sinkRegistry.getAnyActiveSink();
        if (sink != null) {
            StreamChunk chunk = mode == StreamingMode.THINK
                ? StreamChunk.think(intent, text)
                : StreamChunk.chunk(intent, text);
            var emitResult = sink.tryEmitNext(chunk);
            log.info("[{}] Pushed {} chars to SSE for intent={}, emitResult={}",
                mode, text.length(), intent, emitResult);
        } else {
            log.warn("[{}] No active sink for intent={}", mode, intent);
        }
    }

    private void pushDoneToSink(String intent) {
        Sinks.Many<StreamChunk> sink = sinkRegistry.getAnyActiveSink();
        if (sink != null) {
            // 与 SKILL/CHUNK 对齐：只推 streamingDone（COMPLETE），不推中间态 thinkingDone
            var emitResult = sink.tryEmitNext(StreamChunk.streamingDone(intent));
            log.info("[{}] Pushed STREAMING_DONE to SSE for intent={}, emitResult={}",
                mode, intent, emitResult);
        }
    }
}
