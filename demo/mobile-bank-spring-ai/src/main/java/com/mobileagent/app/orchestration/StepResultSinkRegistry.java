package com.mobileagent.app.orchestration;

import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.WorkflowOutput;
import com.mobileagent.app.i18n.TurnContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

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
 * <h3>Sink 定位</h3>
 * <p>所有调用方通过 graphThreadId 精确定位 sink（{@link #getSink(String)}）。
 * StreamingModelInterceptor 从 ModelRequest.context（state.data()）读取 _graphThreadId
 * 来定位 sink，不再依赖共享可变状态（currentStreamableIntent / getAnyActiveSink）。</p>
 */
@Slf4j
@Component
public class StepResultSinkRegistry {

    private final ConcurrentHashMap<String, StepStream> streams = new ConcurrentHashMap<>();

    private record StepStream(Sinks.Many<StreamChunk> sink, ConcurrentHashMap<String, Boolean> balanceCalls,
                              ConcurrentHashMap<PurchaseStep, PurchaseResume> purchaseResumes) { }

    private record PurchaseStep(TurnContext.Frozen execution, String sessionId, String stepId) { }

    public record PurchaseResume(String threadId, FutureTask<WorkflowOutput> result) {
        public WorkflowOutput await() throws Exception {
            result.run();
            try {
                return result.get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            } catch (ExecutionException failed) {
                if (failed.getCause() instanceof Exception cause) throw cause;
                if (failed.getCause() instanceof Error cause) throw cause;
                throw failed;
            }
        }
    }

    /** One purchase resume per step and bound turn, with the same lifetime as the orchestration stream. */
    public PurchaseResume purchaseResume(String graphThreadId, TurnContext.Frozen execution, String sessionId,
                                         String stepId, String threadId, Callable<WorkflowOutput> resume) {
        StepStream stream = streams.get(graphThreadId);
        if (stream == null) return null;
        PurchaseStep step = new PurchaseStep(execution, sessionId, stepId);
        if (threadId == null) return stream.purchaseResumes().get(step);
        return stream.purchaseResumes().computeIfAbsent(step,
                key -> new PurchaseResume(threadId, new FutureTask<>(resume)));
    }

    public enum BalanceCall { ALLOW, REJECT, ALREADY_ALLOWED }

    /** The first balance invocation decides this step. Framework tool updates are isolated per invocation. */
    public BalanceCall claimBalanceCall(String graphThreadId, String stepId, boolean reject) {
        StepStream stream = streams.get(graphThreadId);
        if (stream == null) {
            return BalanceCall.REJECT;
        }
        Boolean existing = stream.balanceCalls().putIfAbsent(stepId, reject);
        if (Boolean.TRUE.equals(existing) || (existing == null && reject)) {
            return BalanceCall.REJECT;
        }
        return existing == null ? BalanceCall.ALLOW : BalanceCall.ALREADY_ALLOWED;
    }

    /** 注册一个sink，返回sink引用供OrchestrationAgent使用 */
    public Sinks.Many<StreamChunk> register(String graphThreadId) {
        Sinks.Many<StreamChunk> sink = Sinks.many().replay().limit(1024);
        streams.put(graphThreadId, new StepStream(sink, new ConcurrentHashMap<>(), new ConcurrentHashMap<>()));
        log.info("[StepResultSinkRegistry] Registered sink for graphThreadId={}", graphThreadId);
        return sink;
    }

    /** 注销sink */
    public void unregister(String graphThreadId) {
        StepStream stream = streams.remove(graphThreadId);
        if (stream != null) {
            stream.sink().tryEmitComplete();
            log.info("[StepResultSinkRegistry] Unregistered sink for graphThreadId={}", graphThreadId);
        }
    }

    /** 获取sink，供L2GraphTool使用 */
    public Sinks.Many<StreamChunk> getSink(String graphThreadId) {
        StepStream stream = streams.get(graphThreadId);
        return stream == null ? null : stream.sink();
    }

    /** 获取sink的Flux，供OrchestrationAgent合并到主管道 */
    public Flux<StreamChunk> getFlux(String graphThreadId) {
        Sinks.Many<StreamChunk> sink = getSink(graphThreadId);
        return sink != null ? sink.asFlux() : Flux.empty();
    }
}
