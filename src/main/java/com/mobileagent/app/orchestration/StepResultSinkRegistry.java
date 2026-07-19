package com.mobileagent.app.orchestration;

import com.mobileagent.app.data.StreamChunk;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * L2子图流式输出桥接注册表
 *
 * <p>问题：L2GraphTool.call()阻塞等待L2子图结果，中间chunk（流式文本增量）被丢弃。
 * 方案：用Sinks.Many桥接L2子图的非终结chunk到编排层的Flux管道。
 *
 * <ul>
 *   <li>OrchestrationAgent在启动编排时注册sink（key=graphThreadId）</li>
 *   <li>L2GraphTool在执行L2子图时，将非终结chunk转发到sink</li>
 *   <li>OrchestrationAgent将sink的flux合并到主SSE输出管道</li>
 *   <li>编排结束时注销sink</li>
 * </ul>
 *
 * <h3>P3 — currentStreamableIntent 归属</h3>
 * <p>当前正在执行的 streamable SKILL 意图名，存储在此处（共享 @Component）：
 * <ul>
 *   <li>StepPreparator: {@link #setCurrentStreamableIntent} 设置（步骤开始执行时）</li>
 *   <li>StreamingModelInterceptor: {@link #getCurrentStreamableIntent} 读取（推送 CHUNK 时）</li>
 *   <li>OrchestrationLifecycleListener: {@link #setCurrentStreamableIntent} 清空（步骤 COMPLETE 后）</li>
 * </ul>
 */
@Slf4j
@Component
public class StepResultSinkRegistry {

    private final ConcurrentHashMap<String, Sinks.Many<StreamChunk>> sinks = new ConcurrentHashMap<>();

    /** 当前正在执行的 streamable SKILL 意图名 — StepPreparator 设置，StreamingModelInterceptor 读取，OrchestrationLifecycleListener 清除 */
    private final AtomicReference<String> currentStreamableIntent = new AtomicReference<>(null);

    /** 读取当前 streamable SKILL 意图名（供 StreamingModelInterceptor 判断是否推送流式 CHUNK） */
    public String getCurrentStreamableIntent() {
        return currentStreamableIntent.get();
    }

    /** 设置当前 streamable SKILL 意图名（StepPreparator 设置 / OrchestrationLifecycleListener 清空） */
    public void setCurrentStreamableIntent(String intent) {
        currentStreamableIntent.set(intent);
    }

    /** 注册一个sink，返回sink引用供OrchestrationAgent使用 */
    public Sinks.Many<StreamChunk> register(String graphThreadId) {
        Sinks.Many<StreamChunk> sink = Sinks.many().replay().limit(1024);
        sinks.put(graphThreadId, sink);
        log.info("[StepResultSinkRegistry] Registered sink for graphThreadId={}", graphThreadId);
        return sink;
    }

    /** 注销sink */
    public void unregister(String graphThreadId) {
        Sinks.Many<StreamChunk> sink = sinks.remove(graphThreadId);
        if (sink != null) {
            sink.tryEmitComplete();
            log.info("[StepResultSinkRegistry] Unregistered sink for graphThreadId={}", graphThreadId);
        }
    }

    /** 获取sink，供L2GraphTool使用 */
    public Sinks.Many<StreamChunk> getSink(String graphThreadId) {
        Sinks.Many<StreamChunk> sink = sinks.get(graphThreadId);
        log.info("[StepResultSinkRegistry][DEBUG-DUP] getSink: graphThreadId={}, exists={}", graphThreadId, sink != null);
        return sink;
    }

    /** 获取sink的Flux，供OrchestrationAgent合并到主管道 */
    public Flux<StreamChunk> getFlux(String graphThreadId) {
        Sinks.Many<StreamChunk> sink = sinks.get(graphThreadId);
        log.info("[StepResultSinkRegistry][DEBUG-DUP] getFlux: graphThreadId={}, exists={}", graphThreadId, sink != null);
        return sink != null ? sink.asFlux() : Flux.empty();
    }

    /**
     * 获取任意一个活跃的 sink — 供 conditionCheckNode 推 SKILL 步骤 COMPLETE 事件。
     * 编排期间通常只有一个活跃 sink（key = graphThreadId）。
     */
    public Sinks.Many<StreamChunk> getAnyActiveSink() {
        // 通常只有一个活跃 sink
        var entry = sinks.entrySet().stream().findFirst();
        if (entry.isPresent()) {
            log.debug("[StepResultSinkRegistry] getAnyActiveSink: found threadId={}", entry.get().getKey());
            return entry.get().getValue();
        }
        return null;
    }
}
