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

import java.util.concurrent.atomic.AtomicReference;

/**
 * SkillStreamingInterceptor — SKILL 步骤流式输出拦截器
 *
 * <h3>功能</h3>
 * <p>对 yml 中配置了 streamable=true 的 SKILL 意图，将 ReactAgent 模型调用的文本输出
 * 逐次推送到 SSE 通道，使前端能看到 SKILL 步骤的渐进式输出。</p>
 *
 * <h3>工作机制</h3>
 * <ol>
 *   <li>StepPreparator 在准备步骤时，如果当前步骤是 streamable SKILL，设置 currentStreamableIntent</li>
 *   <li>本拦截器在每次模型调用后检查 currentStreamableIntent</li>
 *   <li>如果模型输出不含 tool calls（即纯文本输出），将文本推送到 SSE</li>
 *   <li>含 tool calls 的模型输出（中间工具调用轮次）不推送，避免噪声</li>
 *   <li>OrchestrationCondition 在步骤完成时推送 streamingDone 信号（替代 complete）</li>
 * </ol>
 *
 * <h3>仅推送非 tool-call 轮次的原因</h3>
 * <p>SKILL agent 的 ReactAgent 循环中：
 * <ul>
 *   <li>轮次1: "我需要读取技能" + tool_call(read_skill) → 中间步骤，不推送</li>
 *   <li>轮次2: "我需要执行脚本" + tool_call(execute_script) → 中间步骤，不推送</li>
 *   <li>轮次3: "根据分析..." (无 tool_call) → 最终输出，推送</li>
 * </ul>
 * 只有最终输出轮次才对用户有价值，中间轮次是内部协调过程。</p>
 */
@Slf4j
public class SkillStreamingInterceptor extends ModelInterceptor {

    private final StepResultSinkRegistry sinkRegistry;
    /** 当前正在执行的 streamable SKILL 意图名；由 StepPreparator 设置，OrchestrationCondition 清除 */
    private final AtomicReference<String> currentStreamableIntent;

    public SkillStreamingInterceptor(StepResultSinkRegistry sinkRegistry,
                                      AtomicReference<String> currentStreamableIntent) {
        this.sinkRegistry = sinkRegistry;
        this.currentStreamableIntent = currentStreamableIntent;
    }

    @Override
    public String getName() {
        return "SkillStreamingInterceptor";
    }

    @Override
    public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
        ModelResponse response = handler.call(request);

        String streamableIntent = currentStreamableIntent.get();
        if (streamableIntent == null) {
            return response;
        }

        Object message = response.getMessage();

        if (message instanceof AssistantMessage am) {
            // 阻塞模型调用 — 检查是否为纯文本输出（不含 tool calls）
            if (am.getToolCalls() == null || am.getToolCalls().isEmpty()) {
                String text = am.getText();
                if (text != null && !text.isEmpty()) {
                    Sinks.Many<StreamChunk> sink = sinkRegistry.getAnyActiveSink();
                    if (sink != null) {
                        var emitResult = sink.tryEmitNext(StreamChunk.chunk(streamableIntent, text));
                        log.info("[SkillStreamingInterceptor] Pushed {} chars to SSE for intent={}, emitResult={}",
                            text.length(), streamableIntent, emitResult);
                    } else {
                        log.warn("[SkillStreamingInterceptor] No active sink for intent={}", streamableIntent);
                    }
                }
            } else {
                log.debug("[SkillStreamingInterceptor] Skipping tool-call model output for intent={}", streamableIntent);
            }
        } else if (message instanceof Flux<?> flux) {
            // 流式模型调用 — 包装 Flux，逐 chunk 推送（未来框架支持流式模型调用时生效）
            @SuppressWarnings("unchecked")
            Flux<ChatResponse> chatResponseFlux = (Flux<ChatResponse>) flux;

            Flux<ChatResponse> wrappedFlux = chatResponseFlux.doOnNext(chatResponse -> {
                if (chatResponse.getResult() != null
                        && chatResponse.getResult().getOutput() != null) {
                    String delta = chatResponse.getResult().getOutput().getText();
                    if (delta != null && !delta.isEmpty()) {
                        Sinks.Many<StreamChunk> sink = sinkRegistry.getAnyActiveSink();
                        if (sink != null) {
                            sink.tryEmitNext(StreamChunk.chunk(streamableIntent, delta));
                        }
                    }
                }
            });

            return ModelResponse.of(wrappedFlux);
        }

        return response;
    }
}
