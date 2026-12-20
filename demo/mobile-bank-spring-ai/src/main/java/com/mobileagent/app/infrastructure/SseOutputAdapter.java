package com.mobileagent.app.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.StreamChunk;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.reactivestreams.Subscription;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.Disposable;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * SSE输出适配器 — 唯一知道SSE格式的组件
 *
 * 使用SseEmitter（Spring MVC原生），与Spring AI Alibaba官方做法一致:
 *   Flux<StreamChunk> → subscribe → emitter.send() → emitter.complete()
 *
 * 职责:
 * 1. StreamChunk → JSON字符串 → emitter.send()
 * 2. 流结束时发送 [DONE]（OpenAI格式）
 * 3. 设置SSE响应头
 *
 * 不关心业务语义（isTerminal等），只做格式转换
 * L0/L1/L2通过StreamChunk的isTerminal()判断流结束，不依赖SSE
 */
@Slf4j
@Component
public class SseOutputAdapter {

    private static final long DEFAULT_TIMEOUT = 0L; // 无超时（由Flux控制生命周期）
    private static final Duration HEARTBEAT_INTERVAL = Duration.ofSeconds(2);

    private final ObjectMapper objectMapper;

    public SseOutputAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * Flux<StreamChunk> → OpenAI兼容SSE流
     *
     * @param pipeline  业务管道（Flux<StreamChunk>）
     * @param response  HttpServletResponse，用于设置SSE响应头
     * @return SseEmitter — Spring MVC自动处理SSE输出
     *
     * 输出示例:
     *   data: {"type":"CHUNK","intent":"WEALTH_INTERPRET","content":"根据"}
     *   data: {"type":"CHUNK","intent":"WEALTH_INTERPRET","content":"产品信息"}
     *   data: {"type":"COMPLETE","intent":"WEALTH_INTERPRET"}
     *   data: [DONE]
     */
    public SseEmitter toSse(Flux<StreamChunk> pipeline, HttpServletResponse response) {
        SseEmitter emitter = createEmitter();
        AtomicBoolean terminal = new AtomicBoolean();
        AtomicReference<Disposable> heartbeatRef = new AtomicReference<>();

        Runnable stopHeartbeat = () -> {
            Disposable heartbeat = heartbeatRef.getAndSet(null);
            if (heartbeat != null) {
                heartbeat.dispose();
            }
        };

        // 设置SSE响应头（防止Nginx等反向代理缓冲）
        response.addHeader("X-Accel-Buffering", "no");
        response.addHeader(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE);

        BaseSubscriber<StreamChunk> subscriber = new BaseSubscriber<>() {
            @Override
            protected void hookOnSubscribe(Subscription subscription) {
                requestUnbounded();
            }

            @Override
            protected void hookOnNext(StreamChunk chunk) {
                if (terminal.get()) {
                    return;
                }
                try {
                    emitter.send(serialize(chunk), MediaType.TEXT_EVENT_STREAM);
                } catch (Exception e) {
                    if (terminal.compareAndSet(false, true)) {
                        log.warn("[SseAdapter] Failed to send chunk: errorType={}",
                                e.getClass().getSimpleName());
                        emitter.completeWithError(e);
                    }
                    stopHeartbeat.run();
                    cancel();
                }
            }

            @Override
            protected void hookOnComplete() {
                if (!terminal.compareAndSet(false, true)) {
                    return;
                }
                stopHeartbeat.run();
                try {
                    emitter.send("[DONE]", MediaType.TEXT_EVENT_STREAM);
                    emitter.complete();
                } catch (Exception e) {
                    log.warn("[SseAdapter] Failed to send [DONE]: errorType={}",
                            e.getClass().getSimpleName());
                    emitter.completeWithError(e);
                }
            }

            @Override
            protected void hookOnError(Throwable error) {
                if (terminal.compareAndSet(false, true)) {
                    stopHeartbeat.run();
                    log.warn("[SseAdapter] Upstream failed: errorType={}",
                            error.getClass().getSimpleName());
                    emitter.completeWithError(error);
                }
            }
        };

        // A browser disconnect, MVC timeout, or container error must cancel the
        // upstream Flux so lifecycle gauges and durations close symmetrically.
        Runnable cancelUpstream = () -> {
            terminal.set(true);
            stopHeartbeat.run();
            subscriber.dispose();
        };
        emitter.onCompletion(cancelUpstream);
        emitter.onTimeout(cancelUpstream);
        emitter.onError(ignored -> cancelUpstream.run());

        Runnable sendHeartbeat = () -> {
            if (terminal.get()) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().comment("keepalive"));
            } catch (Exception e) {
                if (terminal.compareAndSet(false, true)) {
                    log.debug("[SseAdapter] Heartbeat detected a closed client: errorType={}",
                            e.getClass().getSimpleName());
                    emitter.completeWithError(e);
                }
                cancelUpstream.run();
            }
        };

        Disposable heartbeat = Flux.interval(HEARTBEAT_INTERVAL)
                .subscribe(ignored -> sendHeartbeat.run());
        heartbeatRef.set(heartbeat);
        pipeline.subscribe(subscriber);

        // Synchronous publishers may complete before subscribe() returns.
        if (terminal.get()) {
            stopHeartbeat.run();
        } else {
            // Commit the SSE response immediately so later client cancellation
            // is observable even while the upstream is still waiting on an LLM.
            sendHeartbeat.run();
        }

        return emitter;
    }

    protected SseEmitter createEmitter() {
        return new SseEmitter(DEFAULT_TIMEOUT);
    }

    /**
     * Flux<StreamChunk> → JSON响应（非SSE模式）
     *
     * 取终结chunk → WorkflowOutput → block返回。
     *
     * <p>流式 L2 即使在 JSON 请求下也会产生 CHUNK + 空 content 的 COMPLETE
     * 终结块；只取终结块会把一个实际有内容的回答序列化成 {@code content:null}。
     * JSON 适配器因此在保留终态语义的同时，把 CHUNK 文本聚合到完成结果中，
     * 让 application/json 与 text/event-stream 两条通道返回同一份用户可见回答。
     */
    public Object toJson(Flux<StreamChunk> pipeline) {
        return pipeline
                .collectList()
                .map(this::toJsonOutput)
                .block();
    }

    private com.mobileagent.app.data.WorkflowOutput toJsonOutput(List<StreamChunk> chunks) {
        StreamChunk terminal = chunks.stream()
                .filter(chunk -> chunk.isTerminal()
                        && chunk.getType() != com.mobileagent.app.data.ChunkType.THINK
                        && chunk.getType() != com.mobileagent.app.data.ChunkType.REROUTE)
                .reduce((first, last) -> last)
                .orElse(null);

        if (terminal == null) {
            return chunks.stream()
                    .filter(chunk -> chunk.getType() == com.mobileagent.app.data.ChunkType.CHUNK)
                    .reduce((first, last) -> last)
                    .map(StreamChunk::toWorkflowOutput)
                    .orElse(null);
        }

        if (terminal.getType() == com.mobileagent.app.data.ChunkType.COMPLETE
                && (terminal.getContent() == null || terminal.getContent().isBlank())) {
            String streamedContent = chunks.stream()
                    .filter(chunk -> chunk.getType() == com.mobileagent.app.data.ChunkType.CHUNK)
                    .map(StreamChunk::getContent)
                    .filter(content -> content != null && !content.isEmpty())
                    .reduce("", String::concat);
            if (!streamedContent.isEmpty()) {
                return com.mobileagent.app.data.WorkflowOutput.completed(
                        terminal.getIntent(),
                        streamedContent,
                        terminal.getSummary(),
                        terminal.getBusinessType(),
                        terminal.getBusinessResultCode()).withCards(terminal.getCards()).withKnowledgeEvidence(terminal.getKnowledgeEvidence()).withWireIdentity(terminal.getServerSessionId(), terminal.getServerTurnId(), terminal.getServerTraceId());
            }
        }
        return terminal.toWorkflowOutput();
    }

    private String serialize(StreamChunk chunk) {
        try {
            return objectMapper.writeValueAsString(chunk);
        } catch (JsonProcessingException e) {
            return "{\"type\":\"ERROR\",\"errorMessage\":\"JSON serialization failed\"}";
        }
    }
}
