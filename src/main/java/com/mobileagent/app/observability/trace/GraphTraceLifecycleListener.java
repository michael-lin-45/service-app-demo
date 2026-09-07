package com.mobileagent.app.observability.trace;

import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.observability.SpanNaming;
import com.mobileagent.app.observability.security.DataClassificationPolicy;
import com.mobileagent.app.observability.security.RedactingObservationHandler;
import com.mobileagent.app.observability.security.RedactionService;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;

/**
 * Safe Graph lifecycle tracing for one compiled graph.
 *
 * <p>Identifiers and outcomes are always written. Compact business state
 * ({@code transfer.*}, {@code _latestUserInput}, …) is projected into governed
 * {@code ai.io.prompt}/{@code ai.io.response} (and {@code graph.node.input/output})
 * so Inspector can show node I/O. Full graph state dump remains gated by
 * {@code include-graph-state} (not used here).</p>
 */
public final class GraphTraceLifecycleListener implements GraphLifecycleListener {

    private static final String START = "__START__";
    private static final String END = "__END__";
    private static final int GOVERNED_CONTENT_MAX_CHARS = 8192;
    private static final RedactingObservationHandler SAFE_ATTRIBUTES =
            new RedactingObservationHandler(
                    new RedactionService(DataClassificationPolicy.bankDefaults()));

    private final Tracer tracer;
    private final String graphId;
    private final Map<String, RunTrace> runs = new ConcurrentHashMap<>();

    private static volatile Tracer defaultTracer;

    public GraphTraceLifecycleListener(Tracer tracer, String graphId) {
        this.tracer = tracer;
        this.graphId = normalizeRequired(graphId, "graphId");
    }

    public static void installDefaultTracer(Tracer tracer) {
        if (tracer != null) {
            defaultTracer = tracer;
        }
    }

    public static GraphTraceLifecycleListener usingGlobalTelemetry(String graphId) {
        Tracer resolved = defaultTracer != null
                ? defaultTracer
                : GlobalOpenTelemetry.getTracer(SpanNaming.GRAPH);
        return new GraphTraceLifecycleListener(resolved, graphId);
    }

    public static void finishInstalledListeners(
            CompiledGraph graph,
            Map<String, Object> state,
            String outcome) {
        if (graph == null || state == null) {
            return;
        }
        graph.compileConfig.lifecycleListeners().stream()
                .filter(GraphTraceLifecycleListener.class::isInstance)
                .map(GraphTraceLifecycleListener.class::cast)
                .forEach(listener -> listener.finish(state, outcome));
    }

    @Override
    public void onStart(String nodeId, Map<String, Object> state, RunnableConfig config) {
        String executionId = executionId(state);
        if (executionId == null) {
            return;
        }
        runs.computeIfAbsent(executionId, ignored -> startRun(executionId, nodeId, config));
    }

    @Override
    public void before(String nodeId, Map<String, Object> state, RunnableConfig config, Long timestamp) {
        String executionId = executionId(state);
        if (executionId == null || nodeId == null || START.equals(nodeId) || END.equals(nodeId)) {
            return;
        }
        RunTrace run = runs.computeIfAbsent(
                executionId,
                ignored -> startRun(executionId, START, config));
        Span nodeSpan = tracer.spanBuilder("agent.graph.node " + nodeId)
                .setSpanKind(SpanKind.INTERNAL)
                .setParent(Context.root().with(run.span))
                .setAttribute("ai.span.kind", "GRAPH_NODE")
                .setAttribute("graph.id", graphId)
                .setAttribute("graph.run.id", executionId)
                .setAttribute("graph.node.id", nodeId)
                .startSpan();
        Scope scope = Context.root().with(nodeSpan).makeCurrent();
        AgentSpanContext.set("L2", nodeId, null, null, null);
        writeGovernedIo(nodeSpan, "ai.io.prompt", "graph.node.input", compactStateJson(state));
        run.nodes.computeIfAbsent(nodeId, ignored -> new ConcurrentLinkedDeque<>())
                .addLast(new NodeTrace(nodeSpan, scope, true));
    }

    @Override
    public void after(String nodeId, Map<String, Object> state, RunnableConfig config, Long timestamp) {
        String executionId = executionId(state);
        if (executionId == null) {
            return;
        }
        RunTrace run = runs.get(executionId);
        if (run == null) {
            return;
        }
        NodeTrace node = removeLatest(run, nodeId);
        if (node == null) {
            return;
        }
        node.span.setAttribute("graph.node.outcome", "OK");
        writeGovernedIo(node.span, "ai.io.response", "graph.node.output", compactStateJson(state));
        closeAndEnd(node);
    }

    @Override
    public void onError(
            String nodeId,
            Map<String, Object> state,
            Throwable error,
            RunnableConfig config) {
        String executionId = executionId(state);
        RunTrace run = executionId == null ? null : runs.get(executionId);
        if (run != null) {
            NodeTrace node = removeLatest(run, nodeId);
            if (node != null) {
                markError(node.span, error);
                closeAndEnd(node);
            }
        }
        finish(state, "FAILED", error);
    }

    @Override
    public void onComplete(String nodeId, Map<String, Object> state, RunnableConfig config) {
        if (END.equals(nodeId)) {
            finish(state, "COMPLETED");
        }
    }

    /** Ends a run after normal completion, interruption or a failed terminal check. Idempotent. */
    public void finish(Map<String, Object> state, String outcome) {
        finish(state, outcome, null);
    }

    public String graphId() {
        return graphId;
    }

    private RunTrace startRun(String executionId, String startNode, RunnableConfig config) {
        Span span = tracer.spanBuilder("agent.graph.run " + graphId)
                .setSpanKind(SpanKind.INTERNAL)
                .setParent(parentContext())
                .setAttribute("ai.span.kind", "GRAPH_RUN")
                .setAttribute("graph.id", graphId)
                .setAttribute("graph.run.id", executionId)
                .setAttribute("graph.start.node", startNode == null ? START : startNode)
                .startSpan();
        // 0906 P1-1：图定义快照随 Run 存档（B-3 解法）。governed 通道（8192 预算，同 ai.io.*），
        // 结构化技术数据、不含用户内容；注册表缺失（未注册/导出失败）时不写，前端降级执行链。
        String definition = GraphDefinitionRegistry.definitionJsonOf(graphId);
        if (definition != null) {
            span.setAttribute("graph.definition", definition);
        }
        config.threadId().ifPresent(threadId -> SAFE_ATTRIBUTES.setAttribute(
                span,
                "graph.thread.id.token",
                SAFE_ATTRIBUTES.token("graph-thread", threadId)));
        return new RunTrace(span);
    }

    private static Context parentContext() {
        Span envelope = AgentSpanContext.envelopeSpan();
        if (envelope != null && envelope.getSpanContext().isValid()) {
            return Context.current().with(envelope);
        }
        return Context.current();
    }

    private void finish(Map<String, Object> state, String outcome, Throwable error) {
        String executionId = executionId(state);
        if (executionId == null) {
            return;
        }
        RunTrace run = runs.remove(executionId);
        if (run == null) {
            return;
        }
        run.nodes.values().forEach(nodes -> {
            NodeTrace node;
            while ((node = nodes.pollLast()) != null) {
                if (isErrorOutcome(outcome)) {
                    markError(node.span, error);
                } else {
                    node.span.setAttribute("graph.node.outcome", normalizedOutcome(outcome));
                    writeGovernedIo(node.span, "ai.io.response", "graph.node.output", compactStateJson(state));
                }
                closeAndEnd(node);
            }
        });
        run.span.setAttribute("graph.outcome", normalizedOutcome(outcome));
        if (isErrorOutcome(outcome)) {
            markError(run.span, error);
        }
        run.span.end();
    }

    private static NodeTrace removeLatest(RunTrace run, String nodeId) {
        if (nodeId == null) {
            return null;
        }
        Deque<NodeTrace> nodes = run.nodes.get(nodeId);
        if (nodes == null) {
            return null;
        }
        NodeTrace node = nodes.pollLast();
        if (nodes.isEmpty()) {
            run.nodes.remove(nodeId, nodes);
        }
        return node;
    }

    private static void markError(Span span, Throwable error) {
        span.setStatus(StatusCode.ERROR);
        span.setAttribute("graph.error.type", error == null ? "UNKNOWN" : error.getClass().getSimpleName());
    }

    private static void writeGovernedIo(Span span, String ioKey, String aliasKey, String json) {
        if (!AgentSpanContext.includePromptContent()) {
            return;
        }
        if (span == null || json == null || json.isBlank() || "{}".equals(json)) {
            return;
        }
        String text = json;
        if (text.length() > GOVERNED_CONTENT_MAX_CHARS) {
            text = text.substring(0, GOVERNED_CONTENT_MAX_CHARS) + "…[truncated]";
        }
        span.setAttribute(ioKey, text);
        span.setAttribute(aliasKey, text);
    }

    static String compactStateJson(Map<String, Object> state) {
        if (state == null || state.isEmpty()) {
            return "{}";
        }
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> entry : state.entrySet()) {
            if (!includeStateKey(entry.getKey())) {
                continue;
            }
            String rendered = renderCompactValue(entry.getValue());
            if (rendered == null) {
                continue;
            }
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append('"').append(escapeJson(entry.getKey())).append("\":").append(rendered);
        }
        sb.append('}');
        return sb.toString();
    }

    private static boolean includeStateKey(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        if (key.equals(GraphLifecycleListener.EXECUTION_ID_KEY) || key.startsWith("__")) {
            return false;
        }
        if ("_latestUserInput".equals(key)
                || "receiver".equals(key)
                || "amount".equals(key)
                || "purpose".equals(key)) {
            return true;
        }
        return key.startsWith("transfer.")
                || key.startsWith("bill.")
                || key.startsWith("wealth.");
    }

    private static String renderCompactValue(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        String text = String.valueOf(value);
        if (text.length() > 500) {
            text = text.substring(0, 500) + "…";
        }
        return "\"" + escapeJson(text) + "\"";
    }

    private static String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void closeAndEnd(NodeTrace node) {
        try {
            node.scope.close();
        } finally {
            if (node.pushedCtx) {
                AgentSpanContext.pop();
            }
            node.span.end();
        }
    }

    private static boolean isErrorOutcome(String outcome) {
        String normalized = normalizedOutcome(outcome);
        return "FAILED".equals(normalized) || "ERROR".equals(normalized);
    }

    private static String normalizedOutcome(String outcome) {
        return outcome == null || outcome.isBlank()
                ? "UNKNOWN"
                : outcome.trim().toUpperCase(Locale.ROOT);
    }

    private static String executionId(Map<String, Object> state) {
        if (state == null) {
            return null;
        }
        Object value = state.get(GraphLifecycleListener.EXECUTION_ID_KEY);
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    private static String normalizeRequired(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value.trim();
    }

    private static final class RunTrace {

        private final Span span;
        private final Map<String, Deque<NodeTrace>> nodes = new ConcurrentHashMap<>();

        private RunTrace(Span span) {
            this.span = span;
        }
    }

    private record NodeTrace(Span span, Scope scope, boolean pushedCtx) {
        NodeTrace(Span span, Scope scope) {
            this(span, scope, false);
        }
    }
}
