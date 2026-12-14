package com.mobileagent.app.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import com.mobileagent.app.observability.security.DataClassificationPolicy;
import com.mobileagent.app.observability.security.RedactingObservationHandler;
import com.mobileagent.app.observability.security.RedactionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

import java.util.HashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 装饰 OpenAiChatModel，拦截 call()/stream() 采集 llm.* 5 项指标。
 *
 * 指标清单:
 *   llm.token.input          — 输入 token 数 (Counter, tag: model)
 *   llm.token.output         — 输出 token 数 (Counter, tag: model)
 *   llm.first_token.latency  — 首 token 延迟 (Histogram, tag: model)
 *   llm.operation.duration   — 总操作耗时 (Histogram, tag: model)
 *   llm.error.count          — 错误次数 (Counter, tag: model + error_type)
 *
 * 流式场景 token 采集策略:
 *   1. 优先: 末尾 usage chunk (ChatResponse.getMetadata().getUsage() 非空)
 *   2. 兜底: doOnComplete 时 content.length() / 1.5 估算，标记 token.estimated=true
 *
 * TPOT = (总耗时 - TTFT) / output_tokens，在 Wrapper 内计算。
 *
 * 在 ModelConfig.buildChatModel() 返回处包一层即可，业务代码零改动。
 *
 * ─────────────────────────────────────────────────────────────
 * OTel Span 属性注入 (已实现):
 * ─────────────────────────────────────────────────────────────
 * 当前: 通过 ObsChatModel + AgentSpanContext 已创建含业务属性的 OTel Span
 *       (L0/L1 层级)，并在 span 上注入 session_id / intent / model /
 *       routing.mode 等属性，观测后端可正常展示（含 DomainRouter 确定性路由
 *       补的 L0:DomainRouter span）。下方为可进一步增强的属性清单（非必须）。
 *
 * 已落地的改造:
 *   1. 注入 OpenTelemetry tracer（GlobalOpenTelemetry.getTracer）
 *   2. 在 call()/stream() 入口创建自定义 Span:
 *      - span.setAttribute("session_id", sessionId)
 *      - span.setAttribute("intent", intent)
 *      - span.setAttribute("model", modelName)
 *      - span.setAttribute("routing.mode", "deterministic" | "llm_fallback")
 *   3. 或使用 AOP 切面在 Agent 层（L0/L1/L2）自动注入上下文属性
 *
 * 观测后端已支持: TraceQueryService.extractBusinessAttributes()
 * 会跨所有 Span 查找这些属性并在前端展示。
 */
@Slf4j
public class ObsChatModel implements ChatModel {

    /** 中文/英文混合文本的平均字符数 per token 估算值 */
    private static final double CHARS_PER_TOKEN_ESTIMATE = 1.5;
    private static final RedactingObservationHandler SAFE_ATTRIBUTES =
            new RedactingObservationHandler(
                    new RedactionService(DataClassificationPolicy.bankDefaults()));

    private final ChatModel delegate;
    private final MeterRegistry meterRegistry;
    private final String modelName;

    /**
     * 模型绑定的默认层级/名称。
     * 当 AgentSpanContext (ThreadLocal) 缺失或层级为空时（流式链路 / 跨线程场景 ThreadLocal 丢失），
     * 用此兜底，确保业务 span 始终带 agent.layer，不再退化为 "llm:" 前缀。
     */
    private final String defaultAgentLayer;
    private final String defaultAgentName;

    /** 治理开关（v1.3 D1）：include-prompt/include-completion 开启时把原文写入 span 属性。 */
    private final boolean includePromptContent;
    private final boolean includeCompletionContent;
    private final MetricsRegistry metricsRegistry;

    /** R 轨：该模型实例是否向供应商请求 thinking；开启时才旁路读取独立推理字段。 */
    private final boolean thinkingEnabled;
    private final ReasoningCapture reasoningCapture;
    private final boolean reasoningTransportConfigured;
    private final WealthPosthocExplanation posthocExplanation;
    private final ChatModel posthocModel;
    private final String summaryImplementationRef;
    private static final String SOURCE_INSTANCE = java.util.UUID.randomUUID().toString();
    private static volatile io.opentelemetry.api.trace.Tracer reasoningTracer;

    public static void installReasoningTracer(io.opentelemetry.api.trace.Tracer installed) {
        reasoningTracer = installed;
    }

    private static volatile io.opentelemetry.api.trace.Tracer tracer;

    public static void installTracer(io.opentelemetry.api.trace.Tracer installed) {
        if (installed != null) {
            tracer = installed;
        }
    }

    private static io.opentelemetry.api.trace.Tracer tracer() {
        io.opentelemetry.api.trace.Tracer installed = tracer;
        return installed != null ? installed : GlobalOpenTelemetry.getTracer(SpanNaming.CHAT);
    }

    /**
     * @param delegate          被装饰的原始 ChatModel (如 OpenAiChatModel)
     * @param meterRegistry     Micrometer MeterRegistry (OTel 导出)
     * @param modelName         模型名称，用于 metric tag 与 span 名 (如 "qwen-plus")
     * @param defaultAgentLayer 该模型所属业务层级 (如 "L0" / "L1-LLM1" / "L2")，ThreadLocal 缺失时兜底
     * @param defaultAgentName  该模型的业务名称 (如 "DomainRouter" / "WealthInterpret")，ThreadLocal 缺失时兜底
     */
    public ObsChatModel(ChatModel delegate, MeterRegistry meterRegistry, String modelName,
                        String defaultAgentLayer, String defaultAgentName) {
        this(delegate, meterRegistry, modelName, defaultAgentLayer, defaultAgentName, false, false);
    }

    /**
     * v1.3 D1：治理通道构造器——开启 prompt/completion 原文写入（对应
     * observability.trace.include-prompt / include-completion 配置）。
     */
    public ObsChatModel(ChatModel delegate, MeterRegistry meterRegistry, String modelName,
                        String defaultAgentLayer, String defaultAgentName,
                        boolean includePromptContent, boolean includeCompletionContent) {
        this(delegate, meterRegistry, modelName, defaultAgentLayer, defaultAgentName,
                includePromptContent, includeCompletionContent, null);
    }

    public ObsChatModel(ChatModel delegate, MeterRegistry meterRegistry, String modelName,
                        String defaultAgentLayer, String defaultAgentName,
                        boolean includePromptContent, boolean includeCompletionContent,
                        MetricsRegistry metricsRegistry) {
        this(delegate, meterRegistry, modelName, defaultAgentLayer, defaultAgentName,
                includePromptContent, includeCompletionContent, metricsRegistry, false, null);
    }

    /**
     * R 轨：thinking 开启时旁路读取供应商独立推理字段，产出元数据过程事件。
     *
     * <p>只记录片段数与首/末偏移，不保存原文；正文流不受影响。</p>
     */
    public ObsChatModel(ChatModel delegate, MeterRegistry meterRegistry, String modelName,
                        String defaultAgentLayer, String defaultAgentName,
                        boolean includePromptContent, boolean includeCompletionContent,
                        MetricsRegistry metricsRegistry,
                        boolean thinkingEnabled, ReasoningCapture reasoningCapture) {
        this(delegate, meterRegistry, modelName, defaultAgentLayer, defaultAgentName,
                includePromptContent, includeCompletionContent, metricsRegistry, thinkingEnabled, reasoningCapture, "");
    }

    public ObsChatModel(ChatModel delegate, MeterRegistry meterRegistry, String modelName,
                        String defaultAgentLayer, String defaultAgentName,
                        boolean includePromptContent, boolean includeCompletionContent,
                        MetricsRegistry metricsRegistry, boolean thinkingEnabled, ReasoningCapture reasoningCapture,
                        String summaryImplementationRef) {
        this(delegate, meterRegistry, modelName, defaultAgentLayer, defaultAgentName, includePromptContent,
                includeCompletionContent, metricsRegistry, thinkingEnabled, reasoningCapture, summaryImplementationRef, null, null);
    }

    public ObsChatModel(ChatModel delegate, MeterRegistry meterRegistry, String modelName,
                        String defaultAgentLayer, String defaultAgentName,
                        boolean includePromptContent, boolean includeCompletionContent,
                        MetricsRegistry metricsRegistry, boolean thinkingEnabled, ReasoningCapture reasoningCapture,
                        String summaryImplementationRef, WealthPosthocExplanation posthocExplanation, ChatModel posthocModel) {
        this(delegate, meterRegistry, modelName, defaultAgentLayer, defaultAgentName, includePromptContent,
                includeCompletionContent, metricsRegistry, thinkingEnabled, reasoningCapture, summaryImplementationRef,
                posthocExplanation, posthocModel, thinkingEnabled && reasoningCapture != null);
    }

    public ObsChatModel(ChatModel delegate, MeterRegistry meterRegistry, String modelName,
                        String defaultAgentLayer, String defaultAgentName,
                        boolean includePromptContent, boolean includeCompletionContent,
                        MetricsRegistry metricsRegistry, boolean thinkingEnabled, ReasoningCapture reasoningCapture,
                        String summaryImplementationRef, WealthPosthocExplanation posthocExplanation, ChatModel posthocModel,
                        boolean reasoningTransportConfigured) {
        this.delegate = delegate;
        this.meterRegistry = meterRegistry;
        this.modelName = modelName != null ? modelName : "unknown";
        this.defaultAgentLayer = defaultAgentLayer != null && !defaultAgentLayer.isBlank() ? defaultAgentLayer : "UNKNOWN";
        this.defaultAgentName = defaultAgentName != null && !defaultAgentName.isBlank() ? defaultAgentName : "unknown";
        this.includePromptContent = includePromptContent;
        this.includeCompletionContent = includeCompletionContent;
        this.metricsRegistry = metricsRegistry;
        this.thinkingEnabled = thinkingEnabled;
        this.reasoningCapture = reasoningCapture;
        this.reasoningTransportConfigured = reasoningTransportConfigured;
        this.posthocExplanation = posthocExplanation;
        this.posthocModel = posthocModel;
        this.summaryImplementationRef = summaryImplementationRef != null && summaryImplementationRef.matches("[a-f0-9]{64}")
                ? summaryImplementationRef : "";
    }

    /**
     * Preserve provider-specific options (including ToolCallingChatOptions) through this
     * observability decorator. ReactAgent inspects this contract while it is built.
     */
    @Override
    public ChatOptions getDefaultOptions() {
        return delegate.getDefaultOptions();
    }

    // ==================== 非流式 call() ====================

    @Override
    public ChatResponse call(Prompt prompt) {
        com.mobileagent.app.execution.CancellationGuard.check();
        recordModelCallStarted();
        AtomicBoolean failureRecorded = new AtomicBoolean(false);
        long start = System.nanoTime();
        long startEpochMs = System.currentTimeMillis();
        ResolvedCtx rc = resolve();
        String agentLevel = rc.layer;
        String agentName = rc.name;
        String intent = rc.intent;
        prompt = com.mobileagent.app.i18n.PromptAssembler.decorate(
                prompt,
                com.mobileagent.app.i18n.PromptRole.ofAgentName(agentName),
                com.mobileagent.app.i18n.TurnContext.locale());
        io.opentelemetry.api.trace.Span span = startBusinessSpan(rc);
        // 托管模式：调用方会在解析出业务识别结果后通过 AgentSpanContext.commitIntent 结束 span，
        // 此处仅把 span 引用交回上下文，不自动 end，避免识别结果来不及回填。
        // 注意：必须用 resolve() 时持有的 ctx 强引用(rc.spanCtx)判断 held 与 attachSpan，
        // 不能再次 AgentSpanContext.get()——若 ChatClient.call() 内部切换线程，ThreadLocal 不可见会导致误判。
        boolean held = span != null && rc.spanCtx != null && rc.spanCtx.isHoldSpan();
        if (held) {
            rc.spanCtx.attachSpan(span);
        }
        Scope scope = openScope(span, rc);
        ReasoningCapture.Sink sink = beginReasoningCapture();
        if(sink!=null&&span!=null)sink.bindRawSdkInvocation(span.getSpanContext());
        boolean ended = false;
        try {
            // v1.3 D1：治理通道——开启时把完整 prompt 原文（系统提示词/上下文/用户输入）写入 span
            if (span != null && includePromptContent) {
                setGovernedContent(span, "ai.io.prompt", promptToText(prompt));
            }
            ChatResponse response = delegate.call(prompt);
            if (sink != null && response != null && response.getMetadata() != null) {
                sink.bindSdkCallId(response.getMetadata().getId());
            }
            ReasoningCapture.Snapshot reasoning = endReasoningCapture(sink);
            com.mobileagent.app.execution.CancellationGuard.check();
            long totalNs = System.nanoTime() - start;
            long ttftMs = TimeUnit.NANOSECONDS.toMillis(totalNs);
            boolean emptyResponse = !hasNonBlankAnswer(response);
            if (emptyResponse) {
                recordModelCallFailedOnce(failureRecorded, "empty_response");
                if (span != null) {
                    setSpanAttribute(span, "error.type", "empty_response");
                    span.setStatus(StatusCode.ERROR);
                }
            }
            if (response == null) {
                return null;
            }

            // Set response attributes on span
            if (span != null) {
                // 首 token 绝对 epoch 毫秒（非流式 TTFT == 总耗时，首 token 时刻 ≈ 入口 epoch + ttftMs）
                setSpanAttribute(span, "llm.first_token_time", String.valueOf(startEpochMs + ttftMs));
                Usage usage0 = extractUsage(response);
                if (usage0 != null) {
                    setSpanAttribute(span, "ai.token.input", String.valueOf(usage0.getPromptTokens() != null ? usage0.getPromptTokens() : 0));
                    setSpanAttribute(span, "ai.token.output", String.valueOf(usage0.getCompletionTokens() != null ? usage0.getCompletionTokens() : 0));
                }
                // v1.3 D1：治理通道——完整 completion 原文（ReAct 调工具时正文常空，要带上 TOOL）
                if (includeCompletionContent) {
                    setGovernedContent(span, "ai.io.response", completionToText(response));
                }
                String cause = emitReasoningObserved(span, reasoning);
                Generation result = posthocModel == null ? null : response.getResult();
                if (result != null && result.getOutput() != null && !result.getOutput().hasToolCalls()) {
                    submitPosthoc(prompt, span, cause, result.getMetadata().getFinishReason(), !emptyResponse);
                }
            }

            Usage usage = extractUsage(response);
            if (usage != null) {
                recordMetrics(usage, ttftMs, agentLevel, agentName, intent);
            } else {
                // 非流式无 usage 是小概率事件，用返回内容长度估算
                String content = response.getResult() != null && response.getResult().getOutput() != null
                        ? response.getResult().getOutput().getText() : "";
                long estimatedOutputTokens = content != null
                        ? Math.max(1, Math.round(content.length() / CHARS_PER_TOKEN_ESTIMATE)) : 1;
                long tpotMs = 0; // 非流式 TTFT == 总耗时，TPOT = 0
                recordEstimatedMetrics(0, estimatedOutputTokens, ttftMs, tpotMs, agentLevel, agentName, intent);
            }

            if(sink!=null)sink.rawSdkSucceeded();
            return response;
        } catch (Exception e) {
            if(sink!=null)sink.rawSdkFailed();
            recordError(e, failureRecorded);
            if (span != null) {
                setSpanAttribute(span, "error.type", e.getClass().getSimpleName());
                // 原始 provider 错误补齐（通用契约 error.http_status / error.message）：
                // 沿 cause 链找 HTTP 语义异常（Spring AI NonTransientAiException / RestClient /
                // WebClient），把状态码与描述写进 span，trace 页才能还原 429/401 等直接原因。
                String[] providerError = providerErrorOf(e);
                if (providerError[0] != null) setSpanAttribute(span, "error.http_status", providerError[0]);
                if (providerError[1] != null) setSpanAttribute(span, "error.message", providerError[1]);
                span.setStatus(StatusCode.ERROR);
                // 托管(held)模式: 此处【不】结束 span，交由调用方 commitIntent(fallback 识别结果) 结束并回填 intent。
                // 若此处提前 end，commitIntent 检测到 recording=false 会变成 no-op，
                // 导致 LLM 失败时的兜底 routeType(SWITCH/UNKNOWN) 丢失，#2 意图链退化为 CHAT。
                // 非托管模式: 维持原行为，正常在此 end。
                if (!held) {
                    span.end();
                    ended = true;
                }
            }
            throw e;
        } finally {
            endReasoningCapture(sink);
            if (scope != null) scope.close();
            // 非托管、且非异常已结束的路径：正常自动 end；托管模式交调用方 commitIntent 结束
            if (span != null && !ended && !held) span.end();
        }
    }

    // ==================== 流式 stream() ====================

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        com.mobileagent.app.execution.CancellationGuard.check();
        var frozen = com.mobileagent.app.i18n.TurnContext.boundExecution();
        ResolvedCtx rc = resolve();
        var parent = io.opentelemetry.context.Context.current();
        return Flux.defer(() -> {
            var previous = com.mobileagent.app.i18n.TurnContext.current();
            com.mobileagent.app.i18n.TurnContext.bindCurrent(frozen);
            try {
                com.mobileagent.app.execution.CancellationGuard.check();
                return streamOnce(prompt, rc, parent);
            } finally {
                com.mobileagent.app.i18n.TurnContext.bindCurrent(
                        previous != null && !previous.cancellation().isCancelled() ? previous : null);
            }
        });
    }

    private Flux<ChatResponse> streamOnce(Prompt originalPrompt, ResolvedCtx rc, io.opentelemetry.context.Context parent) {
        recordModelCallStarted();
        AtomicBoolean failureRecorded = new AtomicBoolean(false);
        long start = System.nanoTime();
        long startEpochMs = System.currentTimeMillis();
        String agentLevel = rc.layer;
        String agentName = rc.name;
        String intent = rc.intent;
        Prompt prompt = com.mobileagent.app.i18n.PromptAssembler.decorate(
                originalPrompt,
                com.mobileagent.app.i18n.PromptRole.ofAgentName(agentName),
                com.mobileagent.app.i18n.TurnContext.locale());
        io.opentelemetry.api.trace.Span span = startBusinessSpan(rc, parent);
        // ⚠️ 关键：绝不在装配线程 makeCurrent()。
        // stream() 的 doOnNext/doOnComplete/doOnError 运行在 reactor 调度线程，与此处装配线程不同；
        // 装配线程打开的 Scope 无法在 reactor 线程 close，会残留在被线程池复用的装配线程上 →
        // 下一个请求 startBusinessSpan 误继承该残留上下文为 parent → traceId 跨请求合并、duration 虚高、intent 串标。
        // 业务 span 已在上一行用装配线程"当前(干净)上下文"创建，自带正确 parent 与独立 traceId；
            // 后续仅通过 span 引用直接写属性/结束(setSpanAttribute/span.end())，不依赖 ThreadLocal 当前上下文，故无需 openScope。

            // v1.3 D1：治理通道——完整 prompt 原文（装配线程写入，与 span 创建同线程）
            if (span != null && includePromptContent) {
                setGovernedContent(span, "ai.io.prompt", promptToText(prompt));
            }
        AtomicLong ttftNs = new AtomicLong(0);
        AtomicLong firstTextNs = new AtomicLong(-1);
        AtomicBoolean firstChunk = new AtomicBoolean(true);
        StringBuilder contentAccumulator = new StringBuilder();
        AtomicLong usageInputTokens = new AtomicLong(0);
        AtomicLong usageOutputTokens = new AtomicLong(0);
        AtomicBoolean usageCollected = new AtomicBoolean(false);
        java.util.Set<String> seenToolCallIds = new java.util.LinkedHashSet<>();
        var finishReason = new java.util.concurrent.atomic.AtomicReference<String>();
        AtomicBoolean toolCallSeen = new AtomicBoolean(false);
        // RUN-004 uses the first effective provider output independently of the legacy Span timestamp.
        AtomicLong firstEffectiveOutputNs = new AtomicLong(-1);
        String requestedModel = originalPrompt.getOptions() == null ? null : originalPrompt.getOptions().getModel();
        ReasoningCapture.Sink sink = thinkingEnabled && reasoningCapture != null
                ? reasoningCapture.streamingSink(requestedModel == null || requestedModel.isBlank() ? modelName : requestedModel,
                        !summaryImplementationRef.isEmpty())
                : null;
        if(sink!=null&&span!=null)sink.bindRawSdkInvocation(span.getSpanContext());

        Flux<ChatResponse> responseFlux;
        try {
            responseFlux = delegate.stream(prompt);
        } catch (RuntimeException e) {
            recordError(e, failureRecorded);
            if (span != null) {
                setSpanAttribute(span, "error.type", e.getClass().getSimpleName());
                span.setStatus(StatusCode.ERROR);
                span.end();
            }
            throw e;
        }
        if (responseFlux == null) {
            recordModelCallFailedOnce(failureRecorded, "empty_response");
            if (span != null) {
                setSpanAttribute(span, "error.type", "empty_response");
                span.setStatus(StatusCode.ERROR);
                span.end();
            }
            return Flux.empty();
        }

        // Provider fields stay private even when the observation sink is disabled.
        return (reasoningTransportConfigured ? responseFlux.map(ObsChatModel::withoutSdkReasoning) : responseFlux)
            .doOnNext(response -> {
                if (firstEffectiveOutputNs.get() < 0) {
                    long arrived = System.nanoTime();
                    if (hasEffectiveStreamOutput(response)) {
                        firstEffectiveOutputNs.compareAndSet(-1, arrived - start);
                    }
                }
                if (sink != null && response.getMetadata() != null) {
                    sink.bindSdkCallId(response.getMetadata().getId());
                }
                long now = System.nanoTime();
                // 记录首 token 时间
                if (firstChunk.getAndSet(false)) {
                    ttftNs.set(now - start);
                    // now 为 System.nanoTime()（单调时钟，非 epoch），需用 入口 epoch + 相对耗时 推导首 token 绝对时刻
                    long firstTokenEpoch = startEpochMs + TimeUnit.NANOSECONDS.toMillis(now - start);
                    if (span != null) {
                        setSpanAttribute(span, "llm.first_token_time", String.valueOf(firstTokenEpoch));
                    }
                }
                // 检测末尾 usage chunk
                Usage usage = extractUsage(response);
                if (usage != null) {
                    usageInputTokens.set(usage.getPromptTokens() != null ? usage.getPromptTokens() : 0);
                    usageOutputTokens.set(usage.getCompletionTokens() != null ? usage.getCompletionTokens() : 0);
                    usageCollected.set(true);
                }
                // 累积内容（含 ReAct 工具调用；仅正文会把调工具那一轮误标 empty_response）
                if (response.getResult() != null && response.getResult().getOutput() != null) {
                    org.springframework.ai.chat.messages.AssistantMessage output =
                            response.getResult().getOutput();
                    if (output.getText() != null && !output.getText().isBlank()) {
                        firstTextNs.compareAndSet(-1, now - start);
                    }
                    if (posthocModel != null) {
                        String finish = response.getResult().getMetadata().getFinishReason();
                        if (finish != null && !finish.isBlank()) {
                            finishReason.set(finish);
                        }
                        if (output.hasToolCalls()) {
                            toolCallSeen.set(true);
                        }
                    }
                    String text = output.getText();
                    if (text != null) {
                        contentAccumulator.append(text);
                    }
                    String tools = toolCallsToText(output, seenToolCallIds);
                    if (!tools.isBlank()) {
                        if (contentAccumulator.length() > 0) {
                            contentAccumulator.append('\n');
                        }
                        contentAccumulator.append(tools);
                    }
                }
            })
            .doOnComplete(() -> {
                if(sink!=null)sink.rawSdkSucceeded();
                long totalNs = System.nanoTime() - start;
                ReasoningCapture.Snapshot reasoning = sink == null ? null : sink.snapshot();
                long ttftMs = ttftNs.get() > 0
                        ? TimeUnit.NANOSECONDS.toMillis(ttftNs.get())
                        : TimeUnit.NANOSECONDS.toMillis(totalNs);
                long totalMs = TimeUnit.NANOSECONDS.toMillis(totalNs);
                boolean emptyResponse = contentAccumulator.toString().isBlank();
                if (emptyResponse) {
                    recordModelCallFailedOnce(failureRecorded, "empty_response");
                }

                if (span != null) {
                    if (usageCollected.get()) {
                        setSpanAttribute(span, "ai.token.input", String.valueOf(usageInputTokens.get()));
                        setSpanAttribute(span, "ai.token.output", String.valueOf(usageOutputTokens.get()));
                        if (!emptyResponse && firstTextNs.get() >= 0 && totalNs > firstTextNs.get()
                                && usageOutputTokens.get() > 1) {
                            span.setAttribute("ai.llm.streaming.first_text_ms", firstTextNs.get() / 1_000_000.0);
                            span.setAttribute("ai.llm.streaming.total_ms", totalNs / 1_000_000.0);
                        }
                    }
                    // v1.3 D1：治理通道——流式聚合后的完整 completion 原文
                    if (includeCompletionContent) {
                        setGovernedContent(span, "ai.io.response", contentAccumulator.toString());
                    }
                    if (emptyResponse) {
                        setSpanAttribute(span, "error.type", "empty_response");
                        span.setStatus(StatusCode.ERROR);
                    }
                    String cause = emitReasoningObserved(span, reasoning);
                    if (!toolCallSeen.get()) {
                        submitPosthoc(prompt, span, cause, finishReason.get(), !emptyResponse);
                    }
                    // 不在此 scope.close()：本回调在 reactor 线程执行，与装配线程不同；
                    // 已不再打开装配线程 scope，直接结束 span 即可。
                    span.end();
                }

                long effectiveOutputNs = firstEffectiveOutputNs.get();
                if (effectiveOutputNs >= 0) {
                    safeRecord(() -> recordTtft(TimeUnit.NANOSECONDS.toMillis(effectiveOutputNs), agentLevel, agentName, intent));
                }
                if (usageCollected.get()) {
                    recordStreamMetrics(usageInputTokens.get(), usageOutputTokens.get(), totalMs, agentLevel, agentName, intent);
                } else {
                    // 兜底估算
                    String content = contentAccumulator.toString();
                    long estimatedOutput = content.length() > 0
                            ? Math.max(1, Math.round(content.length() / CHARS_PER_TOKEN_ESTIMATE)) : 1;
                    long tpotMs = (totalMs - ttftMs) / estimatedOutput;
                    recordEstimatedMetrics(0, estimatedOutput, totalMs, tpotMs, agentLevel, agentName, intent);
                    log.debug("[ObsChatModel] Using estimated tokens: contentLen={}, estimatedOutput={}, model={}",
                            content.length(), estimatedOutput, modelName);
                }
            })
            .doOnError(e -> {
                if(sink!=null)sink.rawSdkFailed();
                recordError(e, failureRecorded);
                if (span != null) {
                    setSpanAttribute(span, "error.type", e.getClass().getSimpleName());
                    span.setStatus(StatusCode.ERROR);
                    // 同 doOnComplete：不做 scope.close()，直接结束 span。
                    span.end();
                }
            })
            .doOnCancel(() -> {
                if(sink!=null)sink.rawSdkCancelled();
                // SSE 客户端提前断开时会触发 cancel 而非 complete/error；
                // 若不结束 span 会造成 span 悬挂(永不上报/永不结束)。此处兜底结束。
                if (span != null) {
                    setSpanAttribute(span, "cancelled", "true");
                    span.end();
                }
            })
            // 把本次调用的 Sink 写入 Reactor Context，供 HTTP filter 旁路读取推理字段
            .contextWrite(ctx -> ReasoningCapture.attach(ctx, sink));
    }

    private static ChatResponse withoutSdkReasoning(ChatResponse response) {
        String key = SenseNovaReasoningSseReader.SDK_REASONING_PROPERTY;
        if (response.getResults().stream().noneMatch(result -> result.getOutput().getMetadata().containsKey(key))) {
            return response;
        }
        var generations = response.getResults().stream().map(result -> {
            var output = result.getOutput();
            if (!output.getMetadata().containsKey(key)) {
                return result;
            }
            var properties = new HashMap<>(output.getMetadata());
            properties.remove(key);
            var safe = AssistantMessage.builder().content(output.getText()).properties(properties)
                    .toolCalls(output.getToolCalls()).media(output.getMedia()).build();
            return new Generation(safe, result.getMetadata());
        }).toList();
        return new ChatResponse(generations, response.getMetadata());
    }

    // ==================== 指标记录 ====================

    /**
     * 基于精确 Usage 记录同步模型耗时和 Token 指标。
     *
     * 注意: llm.first_token.latency / llm.operation.duration 必须使用
     * publishPercentileHistogram(true) 而非 publishPercentiles(...)，
     * 否则 Micrometer OTLP 导出器会将其导出为 OTLP Summary 类型，
     * 而观测后端 OtlpParser 只解析 Histogram/Sum/Gauge，导致 TTFT 永远为 0。
     */
    private void recordMetrics(Usage usage, long totalMs,
                               String agentLevel, String agentName, String intent) {
        safeRecord(() -> {
            long inputTokens = usage.getPromptTokens() != null ? usage.getPromptTokens() : 0;
            long outputTokens = usage.getCompletionTokens() != null ? usage.getCompletionTokens() : 0;
            if (metricsRegistry != null) {
                // The governed path is the only producer of the catalog LLM facts.
                // Legacy llm.* meters intentionally stay available only for callers
                // that have not yet supplied a governed registry; emitting both would
                // make the same request appear twice after OTLP ingestion.
                recordGovernedLlmMetrics(inputTokens, outputTokens, totalMs);
                return;
            }

            if (inputTokens > 0) {
                Counter.Builder builder = Counter.builder("llm.token.input")
                        .description("LLM input token count")
                        .tag("model", modelName);
                addBusinessTags(builder, agentLevel, agentName, intent)
                        .register(meterRegistry)
                        .increment(Math.toIntExact(Math.min(inputTokens, Integer.MAX_VALUE)));
            }

            if (outputTokens > 0) {
                Counter.Builder builder = Counter.builder("llm.token.output")
                        .description("LLM output token count")
                        .tag("model", modelName);
                addBusinessTags(builder, agentLevel, agentName, intent)
                        .register(meterRegistry)
                        .increment(Math.toIntExact(Math.min(outputTokens, Integer.MAX_VALUE)));
            }

            buildTimer("llm.operation.duration", "Total LLM operation duration", totalMs, agentLevel, agentName, intent);
        });
    }

    /**
     * 基于精确 Usage 记录流式指标
     */
    private void recordStreamMetrics(long inputTokens, long outputTokens,
                                      long totalMs,
                                      String agentLevel, String agentName, String intent) {
        safeRecord(() -> {
            if (metricsRegistry != null) {
                recordGovernedLlmMetrics(inputTokens, outputTokens, totalMs);
                return;
            }

            if (inputTokens > 0) {
                Counter.Builder builder = Counter.builder("llm.token.input")
                        .tag("model", modelName);
                addBusinessTags(builder, agentLevel, agentName, intent)
                        .register(meterRegistry)
                        .increment(Math.toIntExact(Math.min(inputTokens, Integer.MAX_VALUE)));
            }
            if (outputTokens > 0) {
                Counter.Builder builder = Counter.builder("llm.token.output")
                        .tag("model", modelName);
                addBusinessTags(builder, agentLevel, agentName, intent)
                        .register(meterRegistry)
                        .increment(Math.toIntExact(Math.min(outputTokens, Integer.MAX_VALUE)));
            }
            buildTimer("llm.operation.duration", "Total LLM operation duration", totalMs, agentLevel, agentName, intent);
        });
    }

    /**
     * 兜底估算记录（无 usage chunk 时）
     */
    private void recordEstimatedMetrics(long inputTokens, long outputTokens,
                                         long totalMs, long tpotMs,
                                         String agentLevel, String agentName, String intent) {
        safeRecord(() -> {
            if (metricsRegistry != null) {
                // Estimated tokens are deliberately not published as RUN-011/012:
                // those catalog facts require provider Usage. Keep the quality marker
                // on the legacy compatibility meter and keep the measured duration.
                metricsRegistry.recordCatalogDuration(
                        "RUN-005", totalMs,
                        "model", modelName,
                        "modality", "text");
                Counter.builder("llm.token.estimated")
                        .tag("model", modelName)
                        .register(meterRegistry)
                        .increment();
                return;
            }

            if (inputTokens > 0) {
                Counter.Builder builder = Counter.builder("llm.token.input")
                        .tag("model", modelName);
                addBusinessTags(builder, agentLevel, agentName, intent)
                        .register(meterRegistry)
                        .increment(Math.toIntExact(Math.min(inputTokens, Integer.MAX_VALUE)));
            }
            if (outputTokens > 0) {
                Counter.Builder builder = Counter.builder("llm.token.output")
                        .tag("model", modelName);
                addBusinessTags(builder, agentLevel, agentName, intent)
                        .register(meterRegistry)
                        .increment(Math.toIntExact(Math.min(outputTokens, Integer.MAX_VALUE)));
            }
            buildTimer("llm.operation.duration", "Total LLM operation duration", totalMs, agentLevel, agentName, intent);

            Counter.builder("llm.token.estimated")
                    .tag("model", modelName)
                    .register(meterRegistry)
                    .increment();

            if (tpotMs > 0) {
                Timer.builder("llm.token.per.output.time")
                        .tag("model", modelName)
                        .register(meterRegistry)
                        .record(tpotMs, TimeUnit.MILLISECONDS);
            }
        });
    }

    private void recordGovernedLlmMetrics(long inputTokens, long outputTokens, long totalMs) {
        if (inputTokens > 0) {
            metricsRegistry.recordCatalogCounter(
                    "RUN-011", inputTokens,
                    "model", modelName,
                    "modality", "text");
        }
        if (outputTokens > 0) {
            metricsRegistry.recordCatalogCounter(
                    "RUN-012", outputTokens,
                    "model", modelName,
                    "modality", "text");
        }
        metricsRegistry.recordCatalogDuration(
                "RUN-005", totalMs,
                "model", modelName,
                "modality", "text");
    }

    private void recordTtft(long ttftMs, String agentLevel, String agentName, String intent) {
        if (metricsRegistry != null) {
            metricsRegistry.recordCatalogDuration(
                    "RUN-004", ttftMs,
                    "model", modelName,
                    "modality", "text", "streaming", "true");
            return;
        }
        buildTimer("llm.first_token.latency", "Time to first token", ttftMs, agentLevel, agentName, intent, "streaming", "true");
    }

    /**
     * 构造并注册 LLM Timer，统一打 agent/intent 标签，并强制使用
     * publishPercentileHistogram(true) 以导出为 OTLP Histogram（被后端 OtlpParser 解析）。
     */
    private void buildTimer(String name, String description, long valueMs,
                            String agentLevel, String agentName, String intent, String... extraTags) {
        Timer.Builder tb = Timer.builder(name)
                .description(description)
                .tag("model", modelName)
                .tags(extraTags);
        if (agentLevel != null && !agentLevel.isBlank()) tb.tag("agent.level", agentLevel);
        if (agentName != null && !agentName.isBlank()) tb.tag("agent.name", agentName);
        if (intent != null && !intent.isBlank()) tb.tag("intent", intent);
        tb.publishPercentileHistogram(true)
                .register(meterRegistry)
                .record(valueMs, TimeUnit.MILLISECONDS);
    }

    private Counter.Builder addBusinessTags(
            Counter.Builder builder, String agentLevel, String agentName, String intent) {
        if (agentLevel != null && !agentLevel.isBlank()) builder.tag("agent.level", agentLevel);
        if (agentName != null && !agentName.isBlank()) builder.tag("agent.name", agentName);
        if (intent != null && !intent.isBlank()) builder.tag("intent", intent);
        return builder;
    }

    private static final int PROVIDER_ERROR_MAX = 512;
    private static final java.util.regex.Pattern PROVIDER_SPRING_AI_ERROR =
            java.util.regex.Pattern.compile("^(\\d{3}) - (.*)$", java.util.regex.Pattern.DOTALL);

    /**
     * 从异常 cause 链提取原始 provider 错误码与描述（通用契约，最多下探 12 层）：
     * RestClientResponseException / WebClientResponseException → 状态码 + 响应体；
     * NonTransientAiException → Spring AI 标准 "{code} - {body}" 消息。无 HTTP 语义时返回空。
     */
    static String[] providerErrorOf(Throwable failure) {
        String status = null;
        String message = null;
        Throwable t = failure;
        for (int depth = 0; t != null && depth < 12; depth++, t = t.getCause()) {
            if (t instanceof org.springframework.web.client.RestClientResponseException http) {
                status = String.valueOf(http.getStatusCode().value());
                message = http.getResponseBodyAsString();
                break;
            }
            if (t instanceof org.springframework.web.reactive.function.client.WebClientResponseException http) {
                status = String.valueOf(http.getStatusCode().value());
                message = http.getResponseBodyAsString();
                break;
            }
            if (t instanceof org.springframework.ai.retry.NonTransientAiException ai && ai.getMessage() != null) {
                var m = PROVIDER_SPRING_AI_ERROR.matcher(ai.getMessage());
                if (m.matches()) { status = m.group(1); message = m.group(2); break; }
            }
        }
        if (message != null && message.length() > PROVIDER_ERROR_MAX) {
            message = message.substring(0, PROVIDER_ERROR_MAX) + "…（截断）";
        }
        return new String[] { status, message == null || message.isBlank() ? null : message };
    }

    /**
     * 记录错误指标
     */
    private void recordError(Throwable e, AtomicBoolean failureRecorded) {
        String errorType = e != null ? e.getClass().getSimpleName() : "unknown";
        recordModelCallFailedOnce(failureRecorded, errorType);
        safeRecord(() -> {
            Counter.builder("llm.error.count")
                    .description("LLM error count")
                    .tag("model", modelName)
                    .tag("error_type", errorType)
                    .register(meterRegistry)
                    .increment();
        });
    }

    private void recordModelCallStarted() {
        safeRecord(() -> Counter.builder("llm.call.started")
                .description("LLM call attempts")
                .tag("model", modelName)
                .register(meterRegistry)
                .increment());
    }

    private void recordModelCallFailed(String errorType) {
        safeRecord(() -> Counter.builder("llm.call.failed")
                .description("LLM calls that returned an error or no answer")
                .tag("model", modelName)
                .tag("error_type", errorType == null || errorType.isBlank() ? "unknown" : errorType)
                .register(meterRegistry)
                .increment());
    }

    private void recordModelCallFailedOnce(AtomicBoolean failureRecorded, String errorType) {
        if (failureRecorded != null && failureRecorded.compareAndSet(false, true)) {
            recordModelCallFailed(errorType);
        }
    }

    private static boolean hasNonBlankAnswer(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return false;
        }
        org.springframework.ai.chat.messages.AssistantMessage output = response.getResult().getOutput();
        if (output.hasToolCalls()) {
            return true;
        }
        return output.getText() != null && !output.getText().isBlank();
    }

    private static boolean hasEffectiveStreamOutput(ChatResponse response) {
        for (Generation generation : response.getResults()) {
            AssistantMessage output = generation.getOutput();
            if (output == null) continue;
            if (StringUtils.hasText(output.getText())) return true;
            var toolCalls = output.getToolCalls();
            if (toolCalls != null && toolCalls.stream().anyMatch(call -> call != null
                    && (StringUtils.hasText(call.name()) || StringUtils.hasText(call.arguments())))) return true;
        }
        return false;
    }

    static String completionToText(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return "";
        }
        org.springframework.ai.chat.messages.AssistantMessage output = response.getResult().getOutput();
        StringBuilder sb = new StringBuilder();
        String text = output.getText();
        if (text != null && !text.isBlank()) {
            sb.append("[ASSISTANT] ").append(text);
        }
        String tools = toolCallsToText(output, null);
        if (!tools.isBlank()) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(tools);
        }
        return sb.toString();
    }

    private static String toolCallsToText(
            org.springframework.ai.chat.messages.AssistantMessage output,
            java.util.Set<String> seenIds) {
        if (output == null || !output.hasToolCalls() || output.getToolCalls() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (org.springframework.ai.chat.messages.AssistantMessage.ToolCall toolCall : output.getToolCalls()) {
            if (toolCall == null) {
                continue;
            }
            String id = toolCall.id() != null && !toolCall.id().isBlank()
                    ? toolCall.id()
                    : (nullToEmpty(toolCall.name()) + "|" + nullToEmpty(toolCall.arguments()));
            if (seenIds != null && !seenIds.add(id)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append("[TOOL] ").append(nullToEmpty(toolCall.name()));
            if (toolCall.arguments() != null && !toolCall.arguments().isBlank()) {
                sb.append(' ').append(toolCall.arguments());
            }
        }
        return sb.toString();
    }

    // ==================== Helpers ====================

    // ==================== OTel Span Helpers ====================

    /**
     * 创建含业务属性的 OTel Span。
     * 层级来源优先级:
     *   1. AgentSpanContext (ThreadLocal) 中显式 set 的层级（同步调用路径，含 intent/sessionId 等富属性）
     *   2. 模型构造时绑定的 defaultAgentLayer / defaultAgentName（流式 / ThreadLocal 丢失时兜底，
     *      保证业务 span 始终带 agent.layer，不再退化为 "llm:" 前缀）
     * 如果 Tracer 不可用，返回 null（不影响主业务）。
     */
    private io.opentelemetry.api.trace.Span startBusinessSpan(ResolvedCtx rc) {
        return startBusinessSpan(rc, io.opentelemetry.context.Context.current());
    }

    private io.opentelemetry.api.trace.Span startBusinessSpan(ResolvedCtx rc, io.opentelemetry.context.Context parent) {
        try {
            io.opentelemetry.api.trace.Tracer otelTracer = reasoningTracer != null
                    && (reasoningCapture != null || reasoningTransportConfigured)
                    ? reasoningTracer : tracer();
            String caller = rc.name != null && !rc.name.isBlank() ? rc.name.trim() : "LLM";
            String spanName = caller + "-LLM:" + modelName;

            io.opentelemetry.api.trace.SpanBuilder builder = otelTracer.spanBuilder(spanName)
                    .setSpanKind(SpanKind.INTERNAL).setParent(parent);

            io.opentelemetry.api.trace.Span span = builder.startSpan();

            // Set base attributes directly on span
            setSpanAttribute(span, "agent.name", rc.name != null ? rc.name : modelName);
            setSpanAttribute(span, "model.name", modelName);

            // Set business attributes (null 由 setSpanAttribute 内部兜底跳过)
            setSpanAttribute(span, "agent.layer", rc.layer);
            setSpanAttribute(span, "intent", rc.intent);
            setSpanAttribute(span, "session.id", rc.sessionId);
            setSpanAttribute(span, "user.id", rc.userId);
            setSpanAttribute(span, "session.id.token", SAFE_ATTRIBUTES.token("session", rc.sessionId));
            setSpanAttribute(span, "user.id.token", SAFE_ATTRIBUTES.token("user", rc.userId));
            com.mobileagent.app.i18n.SpanDisplayNames.apply(
                    SAFE_ATTRIBUTES, span, rc.name, com.mobileagent.app.i18n.TurnContext.locale());

            // 构造 Baggage 供子 HTTP span 继承这些业务属性。
            // ⚠️ 切勿在此 makeCurrent()——返回的 Scope 若不 close 会破坏线程 OTel 上下文栈，
            //    线程池复用时下一请求的 server span 会挂到残留上下文 → traceId 跨请求泄漏
            //    （36 请求塌缩成 ~10 traceId、intent 串标、duration 高达 99s+）。
            //    改为存入 rc，由 call()/stream() 与 span 合并进同一个会被 finally 正常 close 的 scope。
            rc.baggage = io.opentelemetry.api.baggage.Baggage.builder()
                    .put("agent.layer", rc.layer != null ? rc.layer : "")
                    .put("intent", rc.intent != null ? rc.intent : "")
                    .put("session.id.token", nullToEmpty(SAFE_ATTRIBUTES.token("session", rc.sessionId)))
                    .build();

            return span;
        } catch (Exception e) {
            log.debug("[ObsChatModel] Failed to create business span: errorType={}",
                    e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 打开覆盖 span + baggage 的单一 OTel Scope。
     * 关键：span 与 baggage 必须合并进【同一个】Scope，由 call()/stream() 在 finally / doOnComplete /
     * doOnError 里统一 close，确保线程 OTel 上下文栈严格平衡——杜绝旧实现中 baggage 单独 makeCurrent()
     * 却从不 close 导致的 traceId 跨请求泄漏。span 为 null 时返回 null（不影响主业务）。
     */
    private Scope openScope(io.opentelemetry.api.trace.Span span, ResolvedCtx rc) {
        if (span == null) return null;
        io.opentelemetry.context.Context ctx = io.opentelemetry.context.Context.current().with(span);
        if (rc != null && rc.baggage != null) {
            ctx = ctx.with(rc.baggage);
        }
        return ctx.makeCurrent();
    }

    // ==================== 上下文解析（ThreadLocal 优先，模型绑定兜底） ====================

    /** 解析后的业务上下文：层级 / 名称 / intent / sessionId / userId / 强引用 ctx */
    private static final class ResolvedCtx {
        String layer;
        String name;
        String intent;
        String sessionId;
        String userId;
        /** 保留进入 call() 时解析到的 AgentSpanContext 强引用，避免 call 期间 ThreadLocal
         *  因线程切换/提前清理而不可见，导致 held 误判为 false、span 被提前 end。 */
        AgentSpanContext spanCtx;
        /** startBusinessSpan 构造的 Baggage：不在 startBusinessSpan 内 makeCurrent（会泄漏未关闭 Scope，
         *  破坏线程 OTel 上下文栈 → traceId 跨请求泄漏），改由 call()/stream() 与 span 合并进同一个
         *  会被 finally 正常 close 的 scope。 */
        io.opentelemetry.api.baggage.Baggage baggage;
    }

    /**
     * 解析业务上下文：
     *   - 优先用 AgentSpanContext (ThreadLocal) 显式 set 的值（同步调用路径，含富属性）
     *   - 层级 / 名称为空时回退到模型构造时绑定的 defaultAgentLayer / defaultAgentName，
     *     彻底消除流式链路 / 跨线程场景下 ThreadLocal 丢失导致的 "llm:" 退化 span。
     */
    private ResolvedCtx resolve() {
        ResolvedCtx rc = new ResolvedCtx();
        AgentSpanContext ctx = AgentSpanContext.get();
        if (ctx != null) {
            rc.layer = ctx.getAgentLayer();
            rc.name = ctx.getAgentName();
            rc.intent = ctx.getIntent();
            rc.sessionId = ctx.getSessionId();
            rc.userId = ctx.getUserId();
            rc.spanCtx = ctx;
        }
        if (rc.layer == null || rc.layer.isBlank()) rc.layer = defaultAgentLayer;
        if (rc.name == null || rc.name.isBlank()) rc.name = defaultAgentName;
        return rc;
    }

    private void setSpanAttribute(io.opentelemetry.api.trace.Span span, String key, String value) {
        try {
            SAFE_ATTRIBUTES.setAttribute(span, key, value);
        } catch (Exception e) {
            log.debug("[ObsChatModel] Failed to set span attribute: key={}, errorType={}",
                    key, e.getClass().getSimpleName());
        }
    }

    /**
     * v1.3 D1 治理通道：仅在 include-prompt/include-completion 开启时直写原文属性。
     *
     * 与 setSpanAttribute 的区别：ai.io.prompt / ai.io.response 键命中 DataClassificationPolicy
     * 的 fail-closed 拒绝（prompt|response 模式），此处是显式的产品决策通道——开关由配置治理
     * （DEMO 开启、生产默认关闭且受 CFG-002 审批约束），超长截断见
     * {@link AgentSpanContext#GOVERNED_CONTENT_MAX_CHARS}（产品口径，非 Spring AI）。
     */
    private void setGovernedContent(io.opentelemetry.api.trace.Span span, String key, String value) {
        try {
            span.setAttribute(key, AgentSpanContext.clipGovernedContent(value));
        } catch (Exception e) {
            log.debug("[ObsChatModel] Failed to set governed content: key={}, errorType={}",
                    key, e.getClass().getSimpleName());
        }
    }

    /**
     * v1.3 D1：Prompt 序列化为可读原文——每条消息一行 `[role] text`，
     * 系统提示词/上下文/用户输入全部可见，供提示词定位与优化。
     * 报文角色只有 SYSTEM / USER / ASSISTANT / TOOL；前端把中间历史标成「历史对话」。
     */
    private String promptToText(Prompt prompt) {
        if (prompt == null) {
            return appendUserFallback("");
        }
        StringBuilder sb = new StringBuilder();
        boolean wroteSystem = false;
        try {
            var sys = prompt.getSystemMessage();
            if (sys != null && sys.getText() != null && !sys.getText().isBlank()) {
                sb.append("[SYSTEM] ").append(sys.getText()).append('\n');
                wroteSystem = true;
            }
        } catch (Exception ignored) {
            // 部分版本 getSystemMessage 可能抛错，回退 instructions
        }
        if (prompt.getInstructions() != null) {
            for (org.springframework.ai.chat.messages.Message message : prompt.getInstructions()) {
                if (message == null) continue;
                String role = message.getMessageType() != null
                        ? message.getMessageType().name() : "UNKNOWN";
                if (wroteSystem && "SYSTEM".equalsIgnoreCase(role)) continue;
                String body = nullToEmpty(message.getText());
                if (body.isBlank() && !"USER".equalsIgnoreCase(role)) continue;
                if ("USER".equalsIgnoreCase(role) && looksLikeAgentInstruction(body)) {
                    role = "SYSTEM";
                }
                sb.append('[').append(role).append("] ").append(body).append('\n');
            }
        }
        return appendUserFallback(sb.toString());
    }

    private static String appendUserFallback(String serialized) {
        String text = serialized == null ? "" : serialized;
        String fallback = AgentSpanContext.currentUserInput();
        if (fallback == null || fallback.isBlank()) {
            return text;
        }
        if (lastUserBlockEquals(text, fallback)) {
            return text;
        }
        return text + "[USER] " + fallback + '\n';
    }

    static boolean lastUserBlockEquals(String text, String user) {
        if (text == null || user == null) {
            return false;
        }
        int idx = text.lastIndexOf("[USER] ");
        if (idx < 0) {
            return false;
        }
        String block = text.substring(idx + 7).strip();
        String want = user.strip();
        return block.equals(want) || block.startsWith(want + "\n");
    }

    static boolean looksLikeAgentInstruction(String text) {
        if (text == null) {
            return false;
        }
        String t = text.strip();
        if (t.length() < 24) {
            return false;
        }
        return (t.startsWith("你是") && (t.contains("专家") || t.contains("助手") || t.contains("分析师")))
                || t.startsWith("You are")
                || t.contains("## Skills System");
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /**
     * 从 ChatResponse 提取 Usage 信息。
     * 优先从 metadata.usage 获取，其次从 metadata 中的 usage 相关 key 获取。
     */
    private Usage extractUsage(ChatResponse response) {
        if (response == null || response.getMetadata() == null) {
            return null;
        }
        Usage usage = response.getMetadata().getUsage();
        if (usage != null) {
            // 验证 usage 是否有效（promptTokens 或 completionTokens 至少有一个 > 0）
            if ((usage.getPromptTokens() != null && usage.getPromptTokens() > 0)
                    || (usage.getCompletionTokens() != null && usage.getCompletionTokens() > 0)) {
                return usage;
            }
        }
        return null;
    }

    /** 安全记录 — try-catch 包裹，不影响主业务 */
    private void safeRecord(Runnable action) {
        try {
            action.run();
        } catch (Exception e) {
            log.warn("[ObsChatModel] Failed to record metric: errorType={}",
                    e.getClass().getSimpleName());
        }
    }

    // ==================== R 轨：推理阶段元数据观测 ====================

    /** 阻塞路径绑定旁路嗅探；未开启 thinking 时返回 null（零额外行为）。 */
    private ReasoningCapture.Sink beginReasoningCapture() {
        if (!thinkingEnabled || reasoningCapture == null) {
            return null;
        }
        return reasoningCapture.bindBlocking(!summaryImplementationRef.isEmpty());
    }

    /** 取快照并解绑；可重复调用。 */
    private ReasoningCapture.Snapshot endReasoningCapture(ReasoningCapture.Sink sink) {
        if (sink == null) {
            return null;
        }
        ReasoningCapture.Snapshot snapshot = sink.snapshot();
        ReasoningCapture.unbindBlocking();
        return snapshot;
    }

    /**
     * 推理元数据过程事件（复用 MODEL_STAGE → REASONING_OBSERVED，不新增 record_kind）。
     *
     * <p>只写 3 个白名单元数据键（observed_fragments / first_offset_ms / last_offset_ms），
     * 不含推理原文、不含字符数或哈希——这些内容层字段需合同批准后才可写。</p>
     */
    private void submitPosthoc(Prompt prompt, io.opentelemetry.api.trace.Span span, String cause,
                               String finishReason, boolean hasAnswer) {
        if (posthocModel != null && cause != null && hasAnswer && "STOP".equalsIgnoreCase(finishReason)) {
            posthocExplanation.submit(posthocModel, prompt, reasoningTracer, span, cause, SOURCE_INSTANCE);
        }
    }

    private String emitReasoningObserved(io.opentelemetry.api.trace.Span span, ReasoningCapture.Snapshot snapshot) {
        if (span == null || snapshot == null || snapshot.fragments() == 0) {
            return null;
        }
        try {
            String traceId = span.getSpanContext().getTraceId();
            String spanId = span.getSpanContext().getSpanId();
            String invocationId = traceId + spanId;
            String sourceInstanceId = SOURCE_INSTANCE;
            String channel = "SPRING_MODEL";
            String sequence = "1";
            String recordId = reasoningRecordId(sourceInstanceId, invocationId);
            StringBuilder data = new StringBuilder();
            data.append("\"observed_fragments\":{\"type\":\"INTEGER\",\"value\":\"")
                    .append(snapshot.fragments()).append("\"}");
            boolean readable = snapshot.summary() != null && !summaryImplementationRef.isEmpty();
            if (readable) {
                appendProcessText(data, "content_state", "READABLE_SUMMARY");
                appendProcessText(data, "content_source", "CAPTURE_SUMMARY");
                appendProcessText(data, "content_text", snapshot.summary());
                appendProcessText(data, "content_sha256", sha256Hex(snapshot.summary()));
                appendProcessText(data, "content_redaction_version", ReasoningCapture.SUMMARY_VERSION);
            }
            String offsets = "";
            if (snapshot.fragments() > 0) {
                data.append(",\"first_offset_ms\":{\"type\":\"INTEGER\",\"value\":\"")
                        .append(snapshot.firstOffsetMs()).append("\"}");
                data.append(",\"last_offset_ms\":{\"type\":\"INTEGER\",\"value\":\"")
                        .append(snapshot.lastOffsetMs()).append("\"}");
                // 合同要求：data 出现 first/last_offset_ms 时，顶层必须同时给 offset_ms + offset_basis + clock_id。
                // 事件在末次推理片段时产出，故 offset_ms 取 last_offset_ms。
                offsets = ",\"offset_ms\":\"" + snapshot.lastOffsetMs() + "\""
                        + ",\"offset_basis\":\"INVOCATION_START\""
                        + ",\"clock_id\":\"monotonic-nanos\"";
            }
            String payload = "{\"schema_version\":\"1\""
                    + ",\"record_id\":\"" + recordId + "\""
                    + ",\"source_instance_id\":\"" + sourceInstanceId + "\""
                    + ",\"source_channel\":\"" + channel + "\""
                    + ",\"source_kind\":\"MODEL_STAGE\""
                    + ",\"model_role\":\"wealth-recommend\""
                    + ",\"record_kind\":\"REASONING_OBSERVED\""
                    + ",\"invocation_id\":\"" + invocationId + "\""
                    + ",\"source_sequence\":\"" + sequence + "\""
                    + ",\"summary_code\":\"INDEPENDENT_REASONING_OBSERVED\""
                    + offsets
                    + (readable ? ",\"implementation_ref\":\"" + summaryImplementationRef + "\"" : "")
                    + ",\"data\":{" + data + "}}";
            span.addEvent("obs.process.record.v1",
                    io.opentelemetry.api.common.Attributes.of(
                            io.opentelemetry.api.common.AttributeKey.stringKey("obs.process.payload"), payload),
                    System.currentTimeMillis() * 1_000_000L, java.util.concurrent.TimeUnit.NANOSECONDS);
            var evidence = snapshot.evidence();
            if (evidence != null) {
                var packet = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
                packet.put("algorithm", "HMAC-SHA-256");
                packet.put("sourcePath", evidence.sourcePath());
                packet.put("providerCallId", evidence.providerCallId());
                packet.put("traceId", traceId);
                packet.put("spanId", spanId);
                packet.put("invocationId", invocationId);
                packet.put("recordId", recordId);
                var digests = packet.putArray("fragments");
                for (var fragment : evidence.fragments()) {
                    var digest = digests.addObject();
                    digest.put("utf8Bytes", fragment.utf8Bytes());
                    digest.put("hmacSha256", fragment.hmacSha256());
                }
                span.setAttribute("obs.process.provider_call_id", evidence.providerCallId());
                span.addEvent("obs.process.fragment-evidence.v1", io.opentelemetry.api.common.Attributes.of(
                        io.opentelemetry.api.common.AttributeKey.stringKey("obs.process.payload"), packet.toString()));
            }
            return recordId;
        } catch (Exception e) {
            log.warn("[ObsChatModel] Failed to emit reasoning metadata event: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    static String reasoningRecordId(String sourceInstance, String invocation) {
        return sha256Hex("[\"mobile-ai-bank-agent\",\"" + sourceInstance
                + "\",\"" + invocation + "\",\"SPRING_MODEL\",\"1\"]");
    }

    private static void appendProcessText(StringBuilder data, String key, String value) {
        data.append(",\"").append(key).append("\":{\"type\":\"TEXT\",\"value\":\"")
                .append(value).append("\"}");
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
