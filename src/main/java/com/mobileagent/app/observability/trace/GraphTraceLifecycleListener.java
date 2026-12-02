package com.mobileagent.app.observability.trace;

import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
 * is projected via {@link GraphNodeIoProjection} into governed
 * {@code ai.io.prompt}/{@code ai.io.response} (and {@code graph.node.input/output}).
 * Input is the projected state at {@code before()}. Output is the <em>delta</em>
 * of projected keys that changed or were added by the node (not a second dump of
 * the full graph). Covers every L2 graph: protocol IO ({@code _latestUserInput}/
 * {@code _outputContent}/{@code _summaryContent}/…) plus each graph's
 * {@code registerCustomKeys}. Full graph state dump remains gated by
 * {@code include-graph-state} (not used here).</p>
 */
public final class GraphTraceLifecycleListener implements GraphLifecycleListener {

    private static final String START = "__START__";
    private static final String END = "__END__";
    private static final RedactingObservationHandler SAFE_ATTRIBUTES =
            new RedactingObservationHandler(
                    new RedactionService(DataClassificationPolicy.bankDefaults()));

    private final Tracer tracer;
    private final String graphId;
    private final boolean captureNodeIo;
    private final Map<String, RunTrace> runs = new ConcurrentHashMap<>();

    private static volatile Tracer defaultTracer;

    public GraphTraceLifecycleListener(Tracer tracer, String graphId) {
        this(tracer, graphId, true);
    }

    private GraphTraceLifecycleListener(Tracer tracer, String graphId, boolean captureNodeIo) {
        this.tracer = tracer;
        this.graphId = normalizeRequired(graphId, "graphId");
        this.captureNodeIo = captureNodeIo;
    }

    public static void installDefaultTracer(Tracer tracer) {
        if (tracer != null) {
            defaultTracer = tracer;
        }
    }

    public static GraphTraceLifecycleListener usingGlobalTelemetry(String graphId) {
        return usingGlobalTelemetry(graphId, true);
    }

    public static GraphTraceLifecycleListener usingGlobalTelemetryWithoutNodeIo(String graphId) {
        return usingGlobalTelemetry(graphId, false);
    }

    private static GraphTraceLifecycleListener usingGlobalTelemetry(String graphId, boolean captureNodeIo) {
        Tracer resolved = defaultTracer != null
                ? defaultTracer
                : GlobalOpenTelemetry.getTracer(SpanNaming.GRAPH);
        return new GraphTraceLifecycleListener(resolved, graphId, captureNodeIo);
    }

    /** L2 图编译时把 KeyStrategy 业务键并入节点 IO 白名单。 */
    public static void registerGraphIoKeys(Collection<String> keys) {
        GraphNodeIoProjection.registerGraphKeys(keys);
    }

    public static void finishInstalledListeners(
            CompiledGraph graph,
            Map<String, Object> state,
            String outcome) {
        finishInstalledListeners(graph, state, outcome, null);
    }

    public static void finishInstalledListeners(
            CompiledGraph graph,
            Map<String, Object> state,
            String outcome,
            String nextNode) {
        if (graph == null || state == null) {
            return;
        }
        graph.compileConfig.lifecycleListeners().stream()
                .filter(GraphTraceLifecycleListener.class::isInstance)
                .map(GraphTraceLifecycleListener.class::cast)
                .forEach(listener -> listener.finish(state, outcome, nextNode));
    }

    @Override
    public void onStart(String nodeId, Map<String, Object> state, RunnableConfig config) {
        String executionId = executionId(state, config);
        if (executionId == null) {
            return;
        }
        runs.computeIfAbsent(executionId, ignored -> startRun(executionId, nodeId, config));
    }

    @Override
    public void before(String nodeId, Map<String, Object> state, RunnableConfig config, Long timestamp) {
        String executionId = executionId(state, config);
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
        bindTurn(state);
        com.mobileagent.app.i18n.SpanDisplayNames.apply(
                SAFE_ATTRIBUTES, nodeSpan, nodeId, turnLocale(state));
        Scope scope = Context.root().with(nodeSpan).makeCurrent();
        AgentSpanContext.set("L2", nodeId, null, null, null);
        Map<String, Object> beforeProjected = Map.of();
        if (captureNodeIo) {
            beforeProjected = projectState(state);
            writeGovernedIo(nodeSpan, "ai.io.prompt", "graph.node.input", compactStateJson(beforeProjected));
        }
        run.nodes.computeIfAbsent(nodeId, ignored -> new ConcurrentLinkedDeque<>())
                .addLast(new NodeTrace(nodeSpan, scope, true, beforeProjected));
        run.seenNodes.add(nodeId);
    }

    @Override
    public void after(String nodeId, Map<String, Object> state, RunnableConfig config, Long timestamp) {
        String executionId = executionId(state, config);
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
        if (captureNodeIo) {
            writeGovernedIo(
                    node.span,
                    "ai.io.response",
                    "graph.node.output",
                    compactMapJson(nodeOutputPayload(nodeId, node.beforeProjected(), state, "OK"), false));
        }
        closeAndEnd(node);
    }

    @Override
    public void onError(
            String nodeId,
            Map<String, Object> state,
            Throwable error,
            RunnableConfig config) {
        String executionId = executionId(state, config);
        RunTrace run = executionId == null ? null : runs.get(executionId);
        if (run != null) {
            NodeTrace node = removeLatest(run, nodeId);
            if (node != null) {
                markError(node.span, error);
                closeAndEnd(node);
            }
        }
        finish(state, "FAILED", error, null);
    }

    @Override
    public void onComplete(String nodeId, Map<String, Object> state, RunnableConfig config) {
        if (END.equals(nodeId)) {
            finish(state, "COMPLETED");
        }
    }

    /** Ends a run after normal completion, interruption or a failed terminal check. Idempotent. */
    public void finish(Map<String, Object> state, String outcome) {
        finish(state, outcome, null, null);
    }

    public void finish(Map<String, Object> state, String outcome, String nextNode) {
        finish(state, outcome, null, nextNode);
    }

    public String graphId() {
        return graphId;
    }

    private static void bindTurn(Map<String, Object> state) {
        if (state == null) {
            return;
        }
        Object turnId = state.getOrDefault("turn.id", state.get("orch_turnId"));
        if (turnId == null) {
            return;
        }
        com.mobileagent.app.i18n.TurnContext.Frozen frozen =
                com.mobileagent.app.i18n.TurnContext.get(String.valueOf(turnId));
        if (frozen != null) {
            com.mobileagent.app.i18n.TurnContext.bindCurrent(frozen);
        }
    }

    private static String turnLocale(Map<String, Object> state) {
        Object locale = state == null ? null : state.getOrDefault("turn.locale", state.get("orch_turnLocale"));
        if (locale != null) {
            return String.valueOf(locale);
        }
        return com.mobileagent.app.i18n.TurnContext.locale();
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
        com.mobileagent.app.i18n.SpanDisplayNames.apply(
                SAFE_ATTRIBUTES, span, "graph.run", com.mobileagent.app.i18n.TurnContext.locale());
        // 0906 P1-1：图定义快照随 Run 存档（B-3 解法）。governed 通道（graph.definition 仍 8192），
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

    private void finish(Map<String, Object> state, String outcome, Throwable error, String nextNode) {
        // nextNode = interruptBefore 暂停点；节点体未执行，故意不补 GRAPH_NODE span。
        String executionId = executionId(state);
        RunTrace run = executionId == null ? null : runs.remove(executionId);
        if (run == null && executionId == null && runs.size() == 1) {
            String only = runs.keySet().iterator().next();
            run = runs.remove(only);
        }
        if (run == null) {
            return;
        }
        run.nodes.forEach((leftoverNodeId, nodes) -> {
            NodeTrace node;
            while ((node = nodes.pollLast()) != null) {
                if (isErrorOutcome(outcome)) {
                    markError(node.span, error);
                } else {
                    String normalized = normalizedOutcome(outcome);
                    node.span.setAttribute("graph.node.outcome", normalized);
                    if (captureNodeIo) {
                        writeGovernedIo(
                                node.span,
                                "ai.io.response",
                                "graph.node.output",
                                compactMapJson(
                                        nodeOutputPayload(leftoverNodeId, node.beforeProjected(), state, normalized),
                                        false));
                    }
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
        if (text.length() > AgentSpanContext.GOVERNED_CONTENT_MAX_CHARS) {
            text = text.substring(0, AgentSpanContext.GOVERNED_CONTENT_MAX_CHARS) + "…[truncated]";
        }
        span.setAttribute(ioKey, text);
        span.setAttribute(aliasKey, text);
    }

    static String compactStateJson(Map<String, Object> state) {
        return compactMapJson(state, true);
    }

    private static String compactMapJson(Map<String, Object> state, boolean filterKeys) {
        if (state == null || state.isEmpty()) {
            return "{}";
        }
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> entry : state.entrySet()) {
            if (filterKeys && !includeStateKey(entry.getKey())) {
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

    static Map<String, Object> projectState(Map<String, Object> state) {
        Map<String, Object> projected = new LinkedHashMap<>();
        if (state == null || state.isEmpty()) {
            return projected;
        }
        for (Map.Entry<String, Object> entry : state.entrySet()) {
            if (!includeStateKey(entry.getKey())) {
                continue;
            }
            projected.put(entry.getKey(), entry.getValue());
        }
        return projected;
    }

    static Map<String, Object> nodeOutputPayload(
            String nodeId,
            Map<String, Object> beforeProjected,
            Map<String, Object> afterState,
            String outcome) {
        Map<String, Object> afterProjected = projectState(afterState);
        Map<String, Object> before = beforeProjected == null ? Map.of() : beforeProjected;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("_nodeId", nodeId);
        payload.put("_outcome", outcome == null ? "OK" : outcome);
        int changed = 0;
        for (Map.Entry<String, Object> entry : afterProjected.entrySet()) {
            if (!before.containsKey(entry.getKey())
                    || !Objects.equals(entry.getValue(), before.get(entry.getKey()))) {
                payload.put(entry.getKey(), entry.getValue());
                changed += 1;
            }
        }
        if (changed == 0) {
            payload.putAll(afterProjected);
        }
        return payload;
    }

    private static boolean includeStateKey(String key) {
        if (key != null && key.equals(GraphLifecycleListener.EXECUTION_ID_KEY)) {
            return false;
        }
        return GraphNodeIoProjection.include(key);
    }

    private static String renderCompactValue(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        if (value instanceof Map<?, ?> map) {
            return renderNestedMap(map);
        }
        String text = String.valueOf(value);
        if (text.length() > 500) {
            text = text.substring(0, 500) + "…";
        }
        return "\"" + escapeJson(text) + "\"";
    }

    /** 嵌套 Map（如 _extractResult）原样序列化，不再按图节点白名单过滤内部字段。 */
    private static String renderNestedMap(Map<?, ?> map) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append('"').append(escapeJson(String.valueOf(entry.getKey()))).append("\":")
                    .append(renderCompactValue(entry.getValue()));
        }
        sb.append('}');
        return sb.toString();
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

    private static String executionId(Map<String, Object> state, RunnableConfig config) {
        String fromState = executionId(state);
        if (fromState != null) {
            return fromState;
        }
        if (config == null) {
            return null;
        }
        return config.threadId()
                .map(text -> text == null || text.isBlank() ? null : text.trim())
                .orElse(null);
    }

    private static String executionId(Map<String, Object> state) {
        if (state == null) {
            return null;
        }
        Object value = state.get(GraphLifecycleListener.EXECUTION_ID_KEY);
        if (value instanceof String text && !text.isBlank()) {
            return text;
        }
        Object thread = state.get("_threadId");
        if (thread instanceof String threadId && !threadId.isBlank()) {
            return threadId;
        }
        return null;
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
        private final Set<String> seenNodes = ConcurrentHashMap.newKeySet();

        private RunTrace(Span span) {
            this.span = span;
        }
    }

    private record NodeTrace(Span span, Scope scope, boolean pushedCtx, Map<String, Object> beforeProjected) {
        NodeTrace(Span span, Scope scope) {
            this(span, scope, false, Map.of());
        }
    }
}
