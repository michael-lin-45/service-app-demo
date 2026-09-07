package com.mobileagent.app.observability;

import com.mobileagent.app.observability.security.DataClassificationPolicy;
import com.mobileagent.app.observability.security.RedactingObservationHandler;
import com.mobileagent.app.observability.security.RedactionService;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Scope;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;

/**
 * Nested ThreadLocal stack for agent business context.
 *
 * <p>{@link #openRouterSpan} pushes a router span and makeCurrent.
 * L1 {@link #commitIntent} ends only the current router span, closes its Scope,
 * and pops back to the L0 envelope — it must never {@code remove()} the envelope.
 * {@link #clear()} drains the stack (wrapL0 {@code doFinally}).
 * {@link #pop()} drops a non-span frame (e.g. ChatService) without ending L0.</p>
 */
public class AgentSpanContext {

    private static final ThreadLocal<Deque<AgentSpanContext>> STACK = new ThreadLocal<>();
    private static final RedactingObservationHandler SAFE_ATTRIBUTES =
            new RedactingObservationHandler(
                    new RedactionService(DataClassificationPolicy.bankDefaults()));
    private static volatile io.opentelemetry.api.trace.Tracer tracer;

    private static io.opentelemetry.api.trace.Tracer tracer() {
        io.opentelemetry.api.trace.Tracer installed = tracer;
        return installed != null ? installed : GlobalOpenTelemetry.getTracer(SpanNaming.APP);
    }

    private String agentLayer;
    private String agentName;
    private String intent;
    private String sessionId;
    private String userId;

    /** 托管模式：true 时 ObsChatModel 不自动 end span，交由调用方 commitIntent 结束 */
    private boolean holdSpan = false;
    /** 托管模式下 ObsChatModel 创建的业务 span 引用，或 openRouterSpan 打开的 router span */
    private Span liveSpan;
    /** openRouterSpan 打开的 Scope，必须在 commit/pop/clear 时关闭 */
    private Scope scope;
    private boolean e2eVisibleWritten;

    private static final int GOVERNED_CONTENT_MAX_CHARS = 8192;
    private static volatile boolean includePromptContent;

    private AgentSpanContext() {}

    public static void installTracer(io.opentelemetry.api.trace.Tracer installed) {
        if (installed != null) {
            tracer = installed;
        }
    }

    public static AgentSpanContext set(String agentLayer, String agentName,
                                        String intent, String sessionId, String userId) {
        Deque<AgentSpanContext> stack = stack();
        AgentSpanContext previous = stack.peekLast();
        AgentSpanContext ctx = new AgentSpanContext();
        ctx.agentLayer = agentLayer;
        ctx.agentName = agentName;
        ctx.intent = intent;
        ctx.sessionId = firstNonBlank(sessionId, previous == null ? null : previous.sessionId);
        ctx.userId = firstNonBlank(userId, previous == null ? null : previous.userId);
        stack.addLast(ctx);
        return ctx;
    }

    /**
     * 托管模式入口：与 set 相同，但标记 holdSpan=true，告知 ObsChatModel 由调用方托管 span。
     * 调用方必须在 LLM 调用后（无论成功/失败）调用 commitIntent(...) 结束并清理。
     */
    public static AgentSpanContext setWithHeldSpan(String agentLayer, String agentName,
                                                   String intent, String sessionId, String userId) {
        AgentSpanContext ctx = set(agentLayer, agentName, intent, sessionId, userId);
        ctx.holdSpan = true;
        return ctx;
    }

    /**
     * 父 router span：{@code {shortLayer}-{agentName}}（如 {@code L0-DomainRouter}）。
     * makeCurrent 后由 ObsChatModel 创建子 LLM span。
     */
    public static AgentSpanContext openRouterSpan(String agentLayer, String agentName,
                                                 String sessionId, String userId, String userInput) {
        AgentSpanContext ctx = set(agentLayer, agentName, null, sessionId, userId);
        try {
            String spanName = routerSpanName(agentLayer, agentName);
            Span span = tracer()
                    .spanBuilder(spanName)
                    .setSpanKind(SpanKind.INTERNAL)
                    .startSpan();
            SAFE_ATTRIBUTES.setAttribute(span, "agent.layer", agentLayer);
            SAFE_ATTRIBUTES.setAttribute(span, "agent.name", agentName);
            SAFE_ATTRIBUTES.setAttribute(span, "session.id.token", SAFE_ATTRIBUTES.token("session", sessionId));
            if (includePromptContent && userInput != null && !userInput.isBlank()) {
                setGovernedContent(span, "ai.io.prompt", "[USER] " + userInput);
            }
            ctx.liveSpan = span;
            ctx.scope = span.makeCurrent();
        } catch (Exception ignored) {
            // Tracer 不可用时不阻断主业务
        }
        return ctx;
    }

    static String routerSpanName(String agentLayer, String agentName) {
        String layer = shortLayer(agentLayer);
        String name = (agentName == null || agentName.isBlank()) ? "Router" : agentName.trim();
        return layer + "-" + name;
    }

    static String shortLayer(String agentLayer) {
        if (agentLayer == null || agentLayer.isBlank()) {
            return "L0";
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("^L(\\d+)", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(agentLayer.trim());
        return matcher.find() ? "L" + matcher.group(1) : agentLayer.trim();
    }

    private static void setGovernedContent(Span span, String key, String value) {
        if (span == null) {
            return;
        }
        String text = value == null ? "" : value;
        if (text.length() > GOVERNED_CONTENT_MAX_CHARS) {
            text = text.substring(0, GOVERNED_CONTENT_MAX_CHARS) + "…[truncated]";
        }
        span.setAttribute(key, text);
    }

    public static AgentSpanContext get() {
        Deque<AgentSpanContext> stack = STACK.get();
        return stack == null || stack.isEmpty() ? null : stack.peekLast();
    }

    /** Bottom-most recording router span (the L0 envelope when wrapL0 opened it). */
    public static Span envelopeSpan() {
        AgentSpanContext env = envelopeContext();
        return env == null ? null : env.liveSpan;
    }

    private static AgentSpanContext envelopeContext() {
        Deque<AgentSpanContext> stack = STACK.get();
        if (stack == null) {
            return null;
        }
        for (AgentSpanContext ctx : stack) {
            if (ctx.liveSpan != null && ctx.liveSpan.isRecording()) {
                return ctx;
            }
        }
        return null;
    }

    public static void recordE2eFirstVisible(long epochMs) {
        AgentSpanContext env = envelopeContext();
        Span span = env == null ? null : env.liveSpan;
        if (span == null || !span.isRecording() || env.e2eVisibleWritten) {
            return;
        }
        env.e2eVisibleWritten = true;
        SAFE_ATTRIBUTES.setAttribute(span, "e2e.first_visible_time", String.valueOf(epochMs));
    }

    public static void annotateEnvelope(String key, String value) {
        Span span = envelopeSpan();
        if (span == null || !span.isRecording()) {
            return;
        }
        SAFE_ATTRIBUTES.setAttribute(span, key, value);
    }

    public static void configureGovernedContent(boolean includePrompt) {
        includePromptContent = includePrompt;
    }

    public static boolean includePromptContent() {
        return includePromptContent;
    }

    /** Write final user reply onto the envelope and drain the stack (wrapL0 doFinally). */
    public static void finishEnvelope(String finalReply) {
        finishEnvelope(envelopeContext(), finalReply);
    }

    /**
     * Close a captured envelope even when {@code doFinally} runs on another thread.
     * Ends the captured span by reference; does not {@link #clear()} the current
     * thread's stack (that stack may belong to a different request).
     */
    public static void finishEnvelope(AgentSpanContext env, String finalReply) {
        if (env != null && env.liveSpan != null && env.liveSpan.isRecording()) {
            if (includePromptContent && finalReply != null && !finalReply.isBlank()) {
                setGovernedContent(env.liveSpan, "ai.io.response", finalReply);
            }
            if (!env.e2eVisibleWritten) {
                env.e2eVisibleWritten = true;
                SAFE_ATTRIBUTES.setAttribute(env.liveSpan, "e2e.first_visible_time",
                        String.valueOf(System.currentTimeMillis()));
            }
        }
        if (env != null) {
            closeScope(env);
            if (env.liveSpan != null && env.liveSpan.isRecording()) {
                env.liveSpan.end();
            }
            removeFromCurrentThread(env);
        }
    }

    private static void removeFromCurrentThread(AgentSpanContext env) {
        Deque<AgentSpanContext> stack = STACK.get();
        if (stack == null) {
            return;
        }
        stack.remove(env);
        if (stack.isEmpty()) {
            STACK.remove();
        }
    }

    /**
     * Drop the current frame without ending a live router span.
     * ChatService uses this instead of {@link #clear()} so the L0 envelope survives.
     */
    public static void pop() {
        Deque<AgentSpanContext> stack = STACK.get();
        if (stack == null || stack.isEmpty()) {
            STACK.remove();
            return;
        }
        AgentSpanContext ctx = stack.removeLast();
        closeScope(ctx);
        if (stack.isEmpty()) {
            STACK.remove();
        }
    }

    public static void clear() {
        Deque<AgentSpanContext> stack = STACK.get();
        if (stack != null) {
            while (!stack.isEmpty()) {
                AgentSpanContext ctx = stack.removeLast();
                closeScope(ctx);
                if (ctx.liveSpan != null && ctx.liveSpan.isRecording()) {
                    ctx.liveSpan.end();
                }
            }
        }
        STACK.remove();
    }

    /** 托管模式：ObsChatModel 在创建 span 后回调，把引用交回上下文 */
    public void attachSpan(Span span) {
        if (this.holdSpan && this.liveSpan == null) {
            this.liveSpan = span;
        }
    }

    /**
     * 回填 intent / routing 到当前（或信封）span，不 end、不 pop。
     * DomainRouter 在 keep-open 信封上只 annotate。
     */
    public void annotateIntent(String intent, Map<String, String> extra) {
        this.intent = intent;
        Span span = this.liveSpan != null ? this.liveSpan : envelopeSpan();
        if (span == null || !span.isRecording()) {
            return;
        }
        try {
            SAFE_ATTRIBUTES.setAttribute(span, "intent", intent);
            if (extra != null) {
                extra.forEach((key, value) -> SAFE_ATTRIBUTES.setAttribute(span, key, value));
            }
        } catch (Exception ignored) {
            // 属性写入失败不影响主业务
        }
        if (includePromptContent && intent != null && !intent.isBlank()) {
            String mode = extra != null ? extra.getOrDefault("routing.mode", "") : "";
            String json = "{\"intent\":\"" + escapeJson(intent) + "\""
                    + (mode == null || mode.isBlank() ? "" : ",\"routing.mode\":\"" + escapeJson(mode) + "\"")
                    + "}";
            setGovernedContent(span, "ai.io.response", json);
        }
    }

    /**
     * 结束当前 router/held span 并 pop 回下层（L0 信封仍 recording）。
     * 禁止 remove 整栈。
     */
    public void commitIntent(String intent, Map<String, String> extra) {
        annotateIntent(intent, extra);
        boolean recording = this.liveSpan != null && this.liveSpan.isRecording();
        if (recording) {
            this.liveSpan.end();
        }
        closeScope(this);
        popThis();
    }

    private void popThis() {
        Deque<AgentSpanContext> stack = STACK.get();
        if (stack == null || stack.isEmpty()) {
            STACK.remove();
            return;
        }
        if (stack.peekLast() == this) {
            stack.removeLast();
        } else {
            stack.remove(this);
        }
        if (stack.isEmpty()) {
            STACK.remove();
        }
    }

    private static Deque<AgentSpanContext> stack() {
        Deque<AgentSpanContext> stack = STACK.get();
        if (stack == null) {
            stack = new ArrayDeque<>();
            STACK.set(stack);
        }
        return stack;
    }

    private static void closeScope(AgentSpanContext ctx) {
        if (ctx == null || ctx.scope == null) {
            return;
        }
        try {
            ctx.scope.close();
        } catch (Exception ignored) {
            // Scope 关闭失败不阻断主业务
        }
        ctx.scope = null;
    }

    private static String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    public boolean isHoldSpan() { return holdSpan; }

    public String getAgentLayer() { return agentLayer; }
    public String getAgentName() { return agentName; }
    public String getIntent() { return intent; }
    public String getSessionId() { return sessionId; }
    public String getUserId() { return userId; }

    private static String firstNonBlank(String preferred, String fallback) {
        if (preferred != null && !preferred.isBlank()) {
            return preferred;
        }
        if (fallback != null && !fallback.isBlank()) {
            return fallback;
        }
        return preferred != null ? preferred : fallback;
    }
}
