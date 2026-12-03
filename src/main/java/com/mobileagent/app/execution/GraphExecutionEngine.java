package com.mobileagent.app.execution;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.streaming.OutputType;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.WorkflowOutput;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.observability.SkillInvocationTrace;
import io.opentelemetry.context.Context;
import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.observability.ObservabilityMetrics;
import com.mobileagent.app.observability.trace.GraphTraceLifecycleListener;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.time.Duration;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.function.Function;

/**
 * Graph执行服务 - 封装官方模式二: interruptBefore + updateState + resume
 *
 * 核心设计:
 * - 统一返回 Flux<StreamChunk>，流式/非流式差异对上层透明
 * - 非流式Graph仍使用 stream()，直接组合订阅以传播取消，完成后读取同一检查点
 * - 流式Graph走 graphResponseStream() 路径（Phase 2启用）
 * - GES是唯一读取 SubGraphRegistry.isStreamable() 的层
 *
 * 关键注意事项:
 * - getState() 必须用原始config（只有threadId），不能用updateState返回的updatedConfig
 * - updateState 第二参数（nodeId）传 null（interruptBefore模式下）
 * - stream 第二参数传 null 表示使用checkpoint中的state
 */
@Slf4j
@Service
public class GraphExecutionEngine {

    public static final String ORCHESTRATED_PURCHASE_REPLY = "fundPurchase.orchestratedReply";
    private static final String PURCHASE_INTENT = "WEALTH_PURCHASE";

    private record ResumeInput(String plannerInput, boolean orchestratedPurchase, String currentReply) {}

    private final SubGraphRegistry subGraphRegistry;
    private final ObservabilityMetrics observabilityMetrics;
    private final MetricsRegistry metricsRegistry;

    @org.springframework.beans.factory.annotation.Value("${orchestration.global.timeout-seconds:300}")
    private int graphTimeoutSeconds = 300;

    public GraphExecutionEngine(SubGraphRegistry subGraphRegistry,
                                ObservabilityMetrics observabilityMetrics,
                                MetricsRegistry metricsRegistry) {
        this.subGraphRegistry = subGraphRegistry;
        this.observabilityMetrics = observabilityMetrics;
        this.metricsRegistry = metricsRegistry;
    }

    /** 生成包含 threadId 的 config */
    private RunnableConfig threadConfig(String threadId) {
        var builder = RunnableConfig.builder().threadId(threadId);
        var frozen = com.mobileagent.app.i18n.TurnContext.current();
        if (frozen != null) builder.addMetadata(CancellableNode.TURN_METADATA, frozen);
        return builder.build();
    }

    /**
     * 首次执行Graph — 统一返回 Flux<StreamChunk>
     *
     * GES闭环: 根据SubGraphRegistry.isStreamable()分流
     * - false → executeBlocking (已验证路径)
     * - true  → executeStreaming (Phase 2启用)
     */
    public Flux<StreamChunk> executeGraph(CompiledGraph graph, String intent,
                                           Map<String, Object> input, String threadId) {
        return withL2Envelope(intent, l2UserInput(input), threadId, config -> {
            boolean streamable = subGraphRegistry.isStreamable(intent);
            if (!streamable) {
                return executeBlocking(graph, intent, input, threadId, config);
            }
            return executeStreaming(graph, intent, input, threadId, config);
        });
    }

    public Flux<StreamChunk> resumeGraph(CompiledGraph graph, String intent,
                                           String userInput, String threadId) {
        return resumeGraph(graph, intent, threadId, new ResumeInput(userInput, false, ""));
    }

    /** Carries the verified current-turn reply separately from the planner's input. */
    public Flux<StreamChunk> resumePurchaseGraph(CompiledGraph graph, String intent,
                                                   String plannerInput, String threadId,
                                                   Optional<String> currentTurnInput) {
        return resumeGraph(graph, intent, threadId, new ResumeInput(plannerInput, true, currentTurnInput.orElse("")));
    }

    private Flux<StreamChunk> resumeGraph(CompiledGraph graph, String intent, String threadId, ResumeInput input) {
        return withL2Envelope(intent, input.plannerInput(), threadId, config -> {
            if (!subGraphRegistry.isStreamable(intent)) {
                return resumeBlocking(graph, intent, threadId, config, input);
            }
            return resumeStreaming(graph, intent, threadId, config, input);
        });
    }

    private Flux<StreamChunk> withL2Envelope(String intent, String userInput, String threadId,
                                             Function<RunnableConfig, Flux<StreamChunk>> inner) {
        return Flux.defer(() -> {
            CancellationGuard.check();
            String name = (intent == null || intent.isBlank()) ? "Skill" : intent.trim();
            // L2 信封只做父子挂载：输入/输出都在子图节点或 LLM 上，避免只写 USER 没有输出。
            AgentSpanContext ctx = AgentSpanContext.openRouterSpan("L2", name, null, null, null);
            SkillInvocationTrace skills = new SkillInvocationTrace(Context.current());
            RunnableConfig config = RunnableConfig.builder(threadConfig(threadId))
                    .addMetadata(SkillInvocationTrace.METADATA_KEY, skills)
                    .build();
            try {
                return inner.apply(config)
                        .doOnNext(chunk -> {
                            if (chunk.getType() == com.mobileagent.app.data.ChunkType.ERROR) skills.fail();
                        })
                        .doOnError(error -> endSkillOnException(skills, error))
                        .doFinally(signal -> {
                            skills.close();
                            AgentSpanContext.finishEnvelope(ctx, null);
                        });
            } catch (RuntimeException failure) {
                endSkillOnException(skills, failure);
                AgentSpanContext.finishEnvelope(ctx, null);
                throw failure;
            }
        });
    }

    private static void endSkillOnException(SkillInvocationTrace skills, Throwable failure) {
        try {
            CancellationGuard.rethrowIfCancelled(failure);
        } catch (CancellationException cancelled) {
            skills.close();
            return;
        }
        skills.fail();
    }

    private static String l2UserInput(Map<String, Object> input) {
        if (input == null) {
            return null;
        }
        Object latest = input.get("_latestUserInput");
        if (latest instanceof String text && !text.isBlank()) {
            return text;
        }
        return null;
    }

    /**
     * 取消 L2 子图 — 注入 _cancelSignal=true 后走 resume 流程
     *
     * <p>GES只做两件事：1) 设cancel信号 2) resume。用户原始输入照常传递。
     * L2子图（LLM模式）检测 _cancelSignal 走 cancelExecution；
     * L2子图（HTTP代理模式）将用户输入（含cancel语义）原样传给后端，由后端处理取消。
     *
     * @param graph     L2 子图
     * @param intent    子图意图名（用于日志和 isStreamable 判断）
     * @param threadId  L2 子图 threadId
     * @param userInput 用户原始输入
     * @return Flux<StreamChunk> 取消结果
     */
    public Flux<StreamChunk> cancelGraph(CompiledGraph graph, String intent, String threadId, String userInput) {
        // 先注入 _cancelSignal，再走 resume 流程
        try {
            RunnableConfig config = threadConfig(threadId);
            Map<String, Object> signalData = new HashMap<>();
            signalData.put("_cancelSignal", true);
            graph.updateState(config, signalData, null);
            log.info("[GraphExec] Cancel signal injected: intent={}", intent);
        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            log.error("[GraphExec] Cancel signal injection failed: intent={}, errorType={}",
                    intent, e.getClass().getSimpleName());
        }
        // cancel信号已注入，走标准resume流程（userInput照常传递）
        return resumeGraph(graph, intent, userInput, threadId);
    }

    // ==================== messages 规范化 — GES 是 L2 子图的唯一入口 ====================

    /**
     * 规范化 messages — 保证传入 L2 graph 的 messages 一定是 List<Message>
     *
     * <p>调用方可以传 String（GES 自动包装为 List.of(new UserMessage(s))），
     * 也可以传 List<Message>（直接透传）。这消灭了整个 ClassCastException bug 类别。
     *
     * <p>如果 messages 缺失但 _latestUserInput 存在，从 _latestUserInput 补建。
     */
    @SuppressWarnings("unchecked")
    private void normalizeMessages(Map<String, Object> input) {
        Object messages = input.get("messages");
        if (messages instanceof String s) {
            input.put("messages", List.of(new UserMessage(s)));
            log.debug("[GraphExec] Normalized messages: String → List<UserMessage>");
        } else if (messages instanceof List<?> list) {
            // 已经是 List，检查是否全是 Message（防御性）
            if (!list.isEmpty() && !(list.get(0) instanceof Message)) {
                // List<String> 或其他非 Message 类型 — 取第一个元素当 String
                input.put("messages", List.of(new UserMessage(String.valueOf(list.get(0)))));
                log.warn("[GraphExec] Normalized messages: List<non-Message> → List<UserMessage>");
            }
            // else: 已经是 List<Message>，不动
        } else if (messages == null) {
            // messages 缺失，从 _latestUserInput 补建
            Object latestInput = input.get("_latestUserInput");
            if (latestInput instanceof String s && !s.isEmpty()) {
                input.put("messages", List.of(new UserMessage(s)));
                log.debug("[GraphExec] Normalized messages: created from _latestUserInput");
            }
        }
    }

    // ==================== 非流式路径（同一订阅完成后读取结果） ====================

    private Flux<StreamChunk> executeBlocking(CompiledGraph graph, String intent,
                                               Map<String, Object> input, String threadId, RunnableConfig config) {
        return Flux.defer(() -> {
            var frozen = com.mobileagent.app.i18n.TurnContext.boundExecution();
            String locale = com.mobileagent.app.i18n.TurnContext.locale();
            try {
                input.put("_threadId", threadId);
                stampTurn(input);
                normalizeMessages(input);
                log.info("[GraphExec] Non-streaming execute: intent={}", intent);
                long startMs = System.currentTimeMillis();
                var timerSample = observabilityMetrics.startWorkflowTimer();
                return TurnDeadline.apply(graph.stream(input, config), frozen, Duration.ofSeconds(graphTimeoutSeconds))
                        .thenMany(Flux.defer(() -> {
                            CancellationGuard.check(frozen);
                            observabilityMetrics.stopWorkflowTimer(timerSample);
                            observabilityMetrics.recordWorkflowDuration(intent, intent, System.currentTimeMillis() - startMs);
                            WorkflowOutput output = checkGraphResult(graph, config, intent);
                            recordOutcome(intent, output);
                            return Flux.just(StreamChunk.fromWorkflowOutput(output));
                        }))
                        .onErrorResume(e -> {
                            CancellationGuard.rethrowIfCancelled(e);
                            log.error("[GraphExec] Non-streaming execute failed: errorType={}", e.getClass().getSimpleName());
                            return Flux.just(StreamChunk.error(com.mobileagent.app.i18n.Messages.get("error.workflow.execute", locale)));
                        });
            } catch (Exception e) {
                CancellationGuard.rethrowIfCancelled(e);
                log.error("[GraphExec] Non-streaming execute setup failed: errorType={}", e.getClass().getSimpleName());
                return Flux.just(StreamChunk.error(com.mobileagent.app.i18n.Messages.get("error.workflow.execute", locale)));
            }
        });
    }

    private Flux<StreamChunk> resumeBlocking(CompiledGraph graph, String intent,
                                               String threadId, RunnableConfig config,
                                               ResumeInput input) {
        return Flux.defer(() -> {
            var frozen = com.mobileagent.app.i18n.TurnContext.boundExecution();
            String locale = com.mobileagent.app.i18n.TurnContext.locale();
            try {
                requireCheckpoint(graph, config, intent, threadId);
                log.info("[GraphExec] Non-streaming resume: intent={}", intent);
                Map<String, Object> updateData = resumeInput(intent, threadId, input);
                long startMs = System.currentTimeMillis();
                var timerSample = observabilityMetrics.startWorkflowTimer();
                RunnableConfig updatedConfig = graph.updateState(config, updateData, null);
                return TurnDeadline.apply(graph.stream(null, updatedConfig), frozen, Duration.ofSeconds(graphTimeoutSeconds))
                        .thenMany(Flux.defer(() -> {
                            CancellationGuard.check(frozen);
                            observabilityMetrics.stopWorkflowTimer(timerSample);
                            observabilityMetrics.recordWorkflowDuration(intent, intent, System.currentTimeMillis() - startMs);
                            WorkflowOutput output = checkGraphResult(graph, config, intent);
                            recordOutcome(intent, output);
                            return Flux.just(StreamChunk.fromWorkflowOutput(output));
                        }))
                        .onErrorResume(e -> {
                            CancellationGuard.rethrowIfCancelled(e);
                            log.error("[GraphExec] Non-streaming resume failed: errorType={}",
                                    e.getClass().getSimpleName());
                            return Flux.just(StreamChunk.error(com.mobileagent.app.i18n.Messages.get("error.workflow.resume", locale)));
                        });
            } catch (MissingCheckpointException e) {
                throw e;
            } catch (Exception e) {
                CancellationGuard.rethrowIfCancelled(e);
                log.error("[GraphExec] Non-streaming resume setup failed: intent={}, errorType={}",
                        intent, e.getClass().getSimpleName());
                return Flux.just(StreamChunk.error(com.mobileagent.app.i18n.Messages.get("error.workflow.resume", locale)));
            }
        });
    }

    // ==================== 流式路径（Phase 2启用，Phase 1为骨架） ====================

    private Flux<StreamChunk> executeStreaming(CompiledGraph graph, String intent,
                                                Map<String, Object> input, String threadId, RunnableConfig config) {
        String locale = com.mobileagent.app.i18n.TurnContext.locale();
        try {
            input.put("_threadId", threadId);
            stampTurn(input);
            normalizeMessages(input);
            log.info("[GraphExec] Streaming execute: intent={}", intent);
            long startMs = System.currentTimeMillis();
            var timerSample = observabilityMetrics.startWorkflowTimer();

            return graph.graphResponseStream(input, config)
                .flatMap(graphResponse -> {
                    StreamChunk chunk = mapStreamingOutput(graphResponse, intent);
                    return chunk != null ? Flux.just(chunk) : Flux.empty();
                })
                .concatWith(Flux.defer(() -> {
                    observabilityMetrics.stopWorkflowTimer(timerSample);
                    observabilityMetrics.recordWorkflowDuration(intent, intent,
                            System.currentTimeMillis() - startMs);
                    StreamChunk terminal = buildStreamingTerminalChunk(graph, config, intent);
                    return Flux.just(terminal);
                }))
                .onErrorResume(e -> {
                    CancellationGuard.rethrowIfCancelled(e);
                    log.error("[GraphExec] Streaming execute failed: errorType={}",
                            e.getClass().getSimpleName());
                    return Flux.just(StreamChunk.error(com.mobileagent.app.i18n.Messages.get("error.workflow.execute", locale)));
                });
        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            log.error("[GraphExec] Streaming execute setup failed: errorType={}",
                    e.getClass().getSimpleName());
            return Flux.just(StreamChunk.error(com.mobileagent.app.i18n.Messages.get("error.workflow.execute", locale)));
        }
    }

    private Flux<StreamChunk> resumeStreaming(CompiledGraph graph, String intent,
                                                String threadId, RunnableConfig config,
                                                ResumeInput input) {
        String locale = com.mobileagent.app.i18n.TurnContext.locale();
        try {
            requireCheckpoint(graph, config, intent, threadId);
            log.info("[GraphExec] Streaming resume: intent={}", intent);

            Map<String, Object> updateData = resumeInput(intent, threadId, input);
            RunnableConfig updatedConfig = graph.updateState(config, updateData, null);
            long startMs = System.currentTimeMillis();
            var timerSample = observabilityMetrics.startWorkflowTimer();

            return graph.graphResponseStream((Map<String, Object>) null, updatedConfig)
                .flatMap(graphResponse -> {
                    StreamChunk chunk = mapStreamingOutput(graphResponse, intent);
                    return chunk != null ? Flux.just(chunk) : Flux.empty();
                })
                .concatWith(Flux.defer(() -> {
                    observabilityMetrics.stopWorkflowTimer(timerSample);
                    observabilityMetrics.recordWorkflowDuration(intent, intent,
                            System.currentTimeMillis() - startMs);
                    StreamChunk terminal = buildStreamingTerminalChunk(graph, config, intent);
                    return Flux.just(terminal);
                }))
                .onErrorResume(e -> {
                    CancellationGuard.rethrowIfCancelled(e);
                    log.error("[GraphExec] Streaming resume failed: errorType={}",
                            e.getClass().getSimpleName());
                    return Flux.just(StreamChunk.error(com.mobileagent.app.i18n.Messages.get("error.workflow.resume", locale)));
                });
        } catch (MissingCheckpointException e) {
            throw e;
        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            log.error("[GraphExec] Streaming resume setup failed: intent={}, errorType={}",
                    intent, e.getClass().getSimpleName());
            return Flux.just(StreamChunk.error(com.mobileagent.app.i18n.Messages.get("error.workflow.resume", locale)));
        }
    }

    /**
     * Resume is only valid when the target graph actually owns a checkpoint for this threadId.
     * When the saver cannot be observed (null compile config / no saver), verification is
     * impossible and the resume is rejected — never silently allowed.
     */
    private void requireCheckpoint(CompiledGraph graph, RunnableConfig config, String intent, String threadId) {
        var compileConfig = graph.compileConfig;
        var saver = compileConfig == null
                ? java.util.Optional.<com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver>empty()
                : compileConfig.checkpointSaver();
        if (saver.isEmpty() || saver.get().get(config).isEmpty()) {
            log.error("[GraphExec] Resume rejected: no checkpoint owned by target graph | intent={}", intent);
            throw new MissingCheckpointException(intent, threadId);
        }
    }

    private Map<String, Object> resumeInput(String intent, String threadId, ResumeInput input) {
        Map<String, Object> updates = new HashMap<>();
        updates.put("_latestUserInput", input.plannerInput());
        updates.put("_threadId", threadId);
        stampTurn(updates);
        updates.put("messages", List.of(new UserMessage(input.plannerInput())));
        if (PURCHASE_INTENT.equalsIgnoreCase(intent)) {
            // Only the confirmation node reads this attempt-bound reply. Other nodes keep the planner input.
            Map<String, Object> confirmation = input.orchestratedPurchase()
                    ? Map.of("turnId", updates.getOrDefault("turn.id", ""), "text", input.currentReply())
                    : Map.of();
            updates.put(ORCHESTRATED_PURCHASE_REPLY, confirmation);
        }
        return updates;
    }

    /**
     * 从GraphResponse提取StreamingOutput → StreamChunk
     *
     * GraphResponse两种形态:
     * - GraphResponse.of(data): output=completedFuture(data), resultValue=null, isDone=false
     *   → 流式chunk走这条路径，必须通过getOutput().join()取值
     * - GraphResponse.done(resultValue): output=null, resultValue有值, isDone=true
     *   → 终结信号走这条路径，通过resultValue()取值
     *
     * 只有 AGENT_MODEL_STREAMING / GRAPH_NODE_STREAMING 产生CHUNK
     * 其他类型(中间节点NodeOutput、FINISHED、TOOL、HOOK)一律过滤
     */
    private StreamChunk mapStreamingOutput(GraphResponse<NodeOutput> graphResponse,
                                           String intent) {
        Object value = extractValue(graphResponse);
        if (value == null) return null;

        if (value instanceof StreamingOutput<?> streaming) {
            OutputType outputType = streaming.getOutputType();
            // Recommendation's internal Agent is not a public answer boundary. Only the
            // verified formatOutput graph-node stream may reach the customer.
            if ("WEALTH_RECOMMEND".equals(intent) && outputType == OutputType.AGENT_MODEL_STREAMING) return null;
            if (outputType == OutputType.AGENT_MODEL_STREAMING
                    || outputType == OutputType.GRAPH_NODE_STREAMING) {
                String chunk = streamingChunk(streaming);
                if (chunk != null && !chunk.isEmpty()) {
                    return StreamChunk.chunk(intent, chunk);
                }
            }
            // FINISHED / TOOL / HOOK → 过滤
        }
        return null; // 普通NodeOutput（中间节点）→ 过滤
    }

    static String streamingChunk(StreamingOutput<?> streaming) {
        if (streaming.message() instanceof AssistantMessage assistantMessage
                && !assistantMessage.hasToolCalls()) {
            return assistantMessage.getText();
        }
        return legacyStreamingChunk(streaming);
    }

    /**
     * Spring AI Alibaba 1.1.2.0 deprecates {@code chunk()} in favor of message-based output,
     * but graph-node streaming can still use the explicit-string constructors where
     * {@code message()} and {@code originData} are both null. Keep the compatibility fallback
     * isolated until the dependency removes those constructors or adds a non-deprecated accessor.
     */
    @SuppressWarnings("deprecation")
    private static String legacyStreamingChunk(StreamingOutput<?> streaming) {
        return streaming.chunk();
    }

    /**
     * 从GraphResponse提取值 — 兼容of()和done()两种形态
     *
     * of(data):  output != null → getOutput().join() 取值
     * done(val): output == null → resultValue() 取值
     */
    private Object extractValue(GraphResponse<NodeOutput> graphResponse) {
        try {
            if (graphResponse.getOutput() != null) {
                return graphResponse.getOutput().join();
            }
            if (graphResponse.resultValue().isPresent()) {
                return graphResponse.resultValue().get();
            }
        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            log.debug("[GraphExec] extractValue failed: errorType={}",
                    e.getClass().getSimpleName());
            throw reactor.core.Exceptions.propagate(e);
        }
        return null;
    }

    /**
     * 构建流式路径的终结chunk
     *
     * 流式COMPLETE不带content（前端已通过CHUNK获得所有文本）
     * ChatHistory的完整文本由BankController.AssistantAccumulator从累积器获取
     */
    private StreamChunk buildStreamingTerminalChunk(CompiledGraph graph, RunnableConfig config,
                                                     String intent) {
        try {
            var snapshot = graph.getState(config);
            if (snapshot == null) {
                // 结果未知 ≠ 完成（与非流式 checkGraphResult 同口径，不记业务成功）
                return StreamChunk.error("操作结果暂无法确认，请稍后在历史记录中查询");
            }

            String nextNode = snapshot.next();
            OverAllState state = snapshot.state();
            String question = state != null ? (String) state.value("_question").orElse("") : "";

            // interruptBefore中断 — 带question
            if (nextNode != null && !nextNode.isEmpty() && !nextNode.equals("__END__")) {
                finishGraphTrace(graph, state, "WAITING_USER", nextNode);
                observabilityMetrics.recordWorkflowInterrupt(intent, nextNode);
                return StreamChunk.interrupted(intent, question);
            }
            // ask→END中断 — 带question
            if (question != null && !question.isEmpty()) {
                finishGraphTrace(graph, state, "WAITING_USER");
                observabilityMetrics.recordWorkflowInterrupt(intent, "askEnd");
                return StreamChunk.interrupted(intent, question);
            }

            // 正常完成：回执与业务码必须从 state 带出（与 checkGraphResult 对齐）。
            // 用户可见文本优先走 CHUNK（节点 streaming_output）；终结块仍携带 content
            // 供 L2 WorkflowOutput / 无 CHUNK 时的 SSE 兜底。
            clearCheckpoint(graph, config, intent);
            finishGraphTrace(graph, state, "COMPLETED");
            return GraphStreamingTerminal.fromState(state, intent);

        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            log.error("[GraphExec] Failed to build streaming terminal chunk: errorType={}",
                    e.getClass().getSimpleName());
            return StreamChunk.error("操作结果暂无法确认，请稍后在历史记录中查询");
        }
    }

    // ==================== 原有方法保留 ====================

    /**
     * 清理已完成Graph的checkpoint — 防止OverAllState垃圾堆积
     *
     * 只在Graph正常完成后调用(INTERRUPTED不能清理,需要保留给resume)。
     * 通过 CompiledGraph.compileConfig.checkpointSaver().release(config) 释放该threadId下的所有checkpoint。
     */
    private void clearCheckpoint(CompiledGraph graph, RunnableConfig config, String intent) {
        try {
            var saverOpt = graph.compileConfig.checkpointSaver();
            if (saverOpt.isPresent()) {
                var tag = saverOpt.get().release(config);
                log.info("[GraphExec] Checkpoint cleared: intent={}, checkpointsRemoved={}",
                        intent, tag.checkpoints().size());
            }
        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            // 清理失败不影响主流程,只记录警告
            log.warn("[GraphExec] Failed to clear checkpoint: intent={}, errorType={}",
                    intent, e.getClass().getSimpleName());
        }
    }

    /**
     * 检查Graph执行结果 — 区分正常完成和中断（非流式路径复用）
     *
     * 中断来源:
     * 1. interruptBefore机制: next()非空且非__END__
     * 2. ask→END条件路由: graph结束但_question非空（兜底，不应触发）
     */
    private WorkflowOutput checkGraphResult(CompiledGraph graph, RunnableConfig config,
                                             String intent) {
        try {
            var snapshot = graph.getState(config);

            if (snapshot == null) {
                // 结果未知 ≠ 成功：写操作在 checkpoint 不可读时不能记业务完成
                log.warn("[GraphExec] getState returned null, result unknown: intent={}", intent);
                return WorkflowOutput.error("操作结果暂无法确认，请稍后在历史记录中查询");
            }

            String nextNode = snapshot.next();
            OverAllState currentState = snapshot.state();
            String question = currentState != null
                    ? (String) currentState.value("_question").orElse("")
                    : "";

            log.info("[GraphExec] Graph result: nextNode={}, questionPresent={}",
                    nextNode, question != null && !question.isEmpty());

            // 判断1: interruptBefore中断 (next()非空且非END)
            if (nextNode != null && !nextNode.isEmpty() && !nextNode.equals("__END__")) {
                log.info("[GraphExec] Interrupted by interruptBefore: nextNode={}, questionChars={}",
                        nextNode, question == null ? 0 : question.length());
                observabilityMetrics.recordWorkflowInterrupt(intent, nextNode);
                finishGraphTrace(graph, currentState, "WAITING_USER", nextNode);
                return WorkflowOutput.interrupted(intent, question);
            }

            // 判断2: ask→END中断 (graph结束但有提问 - 兜底)
            if (question != null && !question.isEmpty()) {
                log.info("[GraphExec] Interrupted by ask→END: questionChars={}",
                        question.length());
                observabilityMetrics.recordWorkflowInterrupt(intent, "askEnd");
                finishGraphTrace(graph, currentState, "WAITING_USER");
                return WorkflowOutput.interrupted(intent, question);
            }

            // 正常完成 — 清理checkpoint,防止OverAllState垃圾堆积
            String content = currentState != null
                    ? (String) currentState.value("_outputContent").orElse("操作已完成")
                    : "操作已完成";

            // D16: 提取 _summaryContent (L2子图产生的业务摘要, 供 markBusinessCompleted 使用)
            String summaryContent = currentState != null
                    ? (String) currentState.value("_summaryContent").orElse(null)
                    : null;
            String businessType = currentState != null
                    ? (String) currentState.value("_businessType").orElse(null)
                    : null;
            String businessResultCode = currentState != null
                    ? (String) currentState.value("_businessResultCode").orElse(null)
                    : null;
            if (summaryContent != null && !summaryContent.isEmpty()) {
                log.info("[GraphExec] Graph completed: contentChars={}, summaryPresent={}",
                        content == null ? 0 : content.length(), summaryContent != null);
            } else {
                log.info("[GraphExec] Graph completed: contentChars={}",
                        content == null ? 0 : content.length());
            }

            clearCheckpoint(graph, config, intent);
            finishGraphTrace(graph, currentState, "COMPLETED");

            // D16: 传播 summaryContent 到 WorkflowOutput，供 AbstractDomainService 写 Memory
            return WorkflowOutput.completed(intent, content,
                    summaryContent == null || summaryContent.isEmpty() ? null : summaryContent,
                    businessType, businessResultCode).withCards(GraphStreamingTerminal.cards(currentState)).withKnowledgeEvidence(GraphStreamingTerminal.knowledge(currentState, intent));

        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            log.error("[GraphExec] Failed to check graph result: errorType={}",
                    e.getClass().getSimpleName());
            return WorkflowOutput.error("操作结果暂无法确认，请稍后在历史记录中查询");
        }
    }

    private void recordOutcome(String intent, WorkflowOutput output) {
        if (output == null || output.getStatus() == null) {
            return;
        }
        if (output.getStatus() == com.mobileagent.app.data.WorkflowStatus.INTERRUPTED) {
            observabilityMetrics.recordWorkflowInterrupt(intent, "interruptBefore");
            metricsRegistry.addUpDown("workflow.pending_approval", 1L, "intent", intent);
        }
    }

    private static void stampTurn(Map<String, Object> input) {
        if (input == null) {
            return;
        }
        com.mobileagent.app.i18n.TurnContext.Frozen frozen = com.mobileagent.app.i18n.TurnContext.current();
        if (frozen == null) {
            return;
        }
        input.put("turn.locale", frozen.locale());
        input.put("turn.id", frozen.turnId());
        if (frozen.productCode() != null) {
            input.put("turn.productCode", frozen.productCode());
        }
        if (!frozen.productCodes().isEmpty()) {
            input.put("turn.productCodes", frozen.productCodes());
        }
    }

    private void finishGraphTrace(CompiledGraph graph, OverAllState state, String outcome) {
        finishGraphTrace(graph, state, outcome, null);
    }

    private void finishGraphTrace(CompiledGraph graph, OverAllState state, String outcome, String nextNode) {
        if (state != null) {
            GraphTraceLifecycleListener.finishInstalledListeners(graph, state.data(), outcome, nextNode);
        }
    }
}
