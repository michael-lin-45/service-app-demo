/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import io.opentelemetry.context.Context;
import io.opentelemetry.api.trace.StatusCode;

/**
 * Real OTLP trace export of one workflow run (GRF-01/05/07 archive leg).
 *
 * <p>The GRAPH_RUN span carries the full canonical definition in the
 * {@code graph.definition} attribute exactly as the platform's OTLP parser archives
 * it - no truncation on this side, UTF-8 intact. When no endpoint is configured the
 * tracer stays absent and nothing is exported (an off SDK is reported, never faked).</p>
 */
public final class ObservedGraphTracer implements AutoCloseable {

    private final SdkTracerProvider provider;
    private final Tracer tracer;

    Span startUnderstandingModel(String operation, WorkflowRequestContext request) {
        return tracer.spanBuilder("bank." + operation + ".understanding.model")
                .setSpanKind(io.opentelemetry.api.trace.SpanKind.CLIENT)
                .setAttribute("session.id", request.sessionId())
                .setAttribute("input.turn.id", request.inputTurnId())
                .setAttribute("system.key", request.systemKey())
                .setAttribute("producer", request.producer())
                .setAttribute("gen_ai.operation.name", "chat")
                .setAttribute("gen_ai.system", "openjiuwen")
                .setAttribute("bank.observation.source", "bank-owned-model-invocation")
                .startSpan();
    }
    private WorkflowAgentTelemetry agentTelemetry;
    // Exact original SDK handles only; Context aliases never enter this registry.
    private final Map<Span, String> inputRoots = new java.util.IdentityHashMap<>();

    private ObservedGraphTracer(SdkTracerProvider provider, Tracer tracer) {
        this.provider = provider;
        this.tracer = tracer;
    }

    static ObservedGraphTracer forProvider(SdkTracerProvider provider) {
        return new ObservedGraphTracer(provider, provider.get("bank-workflow", "1.0.0"));
    }

    Tracer modelTracer() { return tracer; }

    Span inputSpan(String sessionId) {
        return inputSpan(sessionId, null);
    }

    Span inputSpan(String sessionId, String userId) {
        var builder = tracer.spanBuilder("workflow.input").setParent(Context.root())
                .setAttribute("ai.span.kind", "HTTP")
                .setAttribute("http.request.method", "POST")
                .setAttribute("url.path", "/api/jiuwen/workflow-bank/chat")
                .setAttribute("session.id", sessionId)
                .setAttribute("system.key", WorkflowBankApplication.SYSTEM_KEY);
        if (userId != null && !userId.isBlank()) {
            builder.setAttribute("user.id", userId.trim());
        }
        Span root = builder.startSpan();
        synchronized (inputRoots) { inputRoots.put(root, null); }
        return root;
    }

    /** No business decision: absent/nonrecording/alias roots are observation-only missing sources. */
    boolean bindInputExecution(Span root, WorkflowRequestContext request) {
        var execution = inputExecution(request);
        if (root == null || execution == null || !root.isRecording()
                || !OwnedSpanContexts.sameIdentity(root.getSpanContext(), Span.fromContext(request.observationContext()).getSpanContext())) return false;
        synchronized (inputRoots) {
            if (!inputRoots.containsKey(root)) return false;
            String bound = inputRoots.get(root);
            if (bound != null) return bound.equals(execution.executionId());
            root.setAttribute("bank.input.execution.id", execution.executionId())
                    .setAttribute("bank.input.execution.version", com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputTurnBoundaryFactory.INPUT_EXECUTION_VERSION)
                    .setAttribute("bank.input.execution.source_mode", com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputTurnBoundaryFactory.INPUT_EXECUTION_SOURCE_MODE);
            inputRoots.put(root, execution.executionId());
            return true;
        }
    }

    void releaseInputSpan(Span root) { synchronized (inputRoots) { inputRoots.remove(root); } }

    static com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputExecutionIdentity inputExecution(WorkflowRequestContext request) {
        if (request == null || !WorkflowBankApplication.SYSTEM_KEY.equals(request.systemKey())
                || !WorkflowBankApplication.PRODUCER.equals(request.producer())) return null;
        var execution = request.inputExecution();
        return execution != null && execution.matches(request.systemKey(), request.producer(), request.sessionId(), request.inputTurnId())
                ? execution : null;
    }

    private static void inputAttributes(io.opentelemetry.api.trace.SpanBuilder builder, WorkflowRequestContext request) {
        var execution = inputExecution(request);
        if (execution != null) builder.setAttribute("bank.input.execution.id", execution.executionId())
                .setAttribute("bank.input.execution.version", com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputTurnBoundaryFactory.INPUT_EXECUTION_VERSION)
                .setAttribute("bank.input.execution.source_mode", com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputTurnBoundaryFactory.INPUT_EXECUTION_SOURCE_MODE);
    }

    synchronized WorkflowAgentTelemetry agentTelemetry() {
        if (agentTelemetry == null) {
            agentTelemetry = new WorkflowAgentTelemetry(tracer);
        }
        return agentTelemetry;
    }

    ExecutionTrace executionTrace(WorkflowRequestContext request, Map<String, WorkflowPlanCompiler.RunDefinition> runs) {
        return new ExecutionTrace(request, runs);
    }

    final class ExecutionTrace implements WorkflowExecutionObserver {
        private final WorkflowRequestContext request;
        private final com.bankdemo.jiuwen.result.meter.TrustedExecution.P05RequestContext inputRequest;
        private final com.bankdemo.jiuwen.result.meter.TrustedExecution.AgentExecutionIdentity inputAgent;
        private final Map<String, WorkflowPlanCompiler.RunDefinition> definitions;
        private final Map<String, RunLease> leases = new ConcurrentHashMap<>();
        // Admission and the return boundary share the same lock, even before the first node enters.
        private final Set<String> returnedBeforeEntry = new HashSet<>();
        private boolean finishStarted;
        private final class RunLease {
            final Span span;
            final java.util.concurrent.CompletableFuture<Void> closed = new java.util.concurrent.CompletableFuture<>();
            int activeNodes = 1;
            boolean failedNode, completedEnd, ended;
            String terminal;
            String lifecycleSource;
            RunLease(Span span) { this.span = span; }
            synchronized boolean entered() {
                if (lifecycleSource != null) return false;
                activeNodes++;
                return true;
            }
            synchronized void nodeEnded(boolean success, boolean end) {
                failedNode |= !success;
                completedEnd |= success && end;
                activeNodes--;
                tryEnd();
            }
            synchronized void requestClose(String state, String source) {
                if (lifecycleSource != null) return;
                terminal = state;
                lifecycleSource = source;
            }
            synchronized void tryEnd() {
                if (lifecycleSource == null || activeNodes != 0 || ended) return;
                ended = true;
                // A successful delegate return leaves the outcome to this run's own settled nodes.
                if (terminal == null) {
                    terminal = failedNode ? "FAILED" : completedEnd ? "COMPLETED" : "UNKNOWN";
                }
                span.setAttribute("graph.run.lifecycle.source", lifecycleSource);
                span.setAttribute("graph.run.state", terminal);
                if ("COMPLETED".equals(terminal)) span.setStatus(StatusCode.OK);
                else if (!"UNKNOWN".equals(terminal)) span.setStatus(StatusCode.ERROR);
                span.end();
                closed.complete(null);
            }
        }
        private boolean cancelled(Throwable failure) {
            var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable,Boolean>());
            for (var cause = failure; cause != null && seen.add(cause); cause = cause.getCause())
                if (cause instanceof java.util.concurrent.CancellationException || cause instanceof InterruptedException)
                    return true;
            return false;
        }
        public void childReturned(WorkflowRunScope parent, String parentNodeId, Throwable failure, boolean cancellationObserved) {
            var own = definitions.get(parent.runId());
            if (own == null || !own.scope().equals(parent)
                    || !request.systemKey().equals(parent.systemKey()) || !request.producer().equals(parent.producer())
                    || !request.sessionId().equals(parent.sessionId()) || !request.inputTurnId().equals(parent.inputTurnId())) return;
            final String terminal;
            if (failure == null) {
                terminal = null;
            } else {
                terminal = cancellationObserved || cancelled(failure) ? "CANCELLED" : "FAILED";
            }
            definitions.values().stream().filter(d -> parent.runId().equals(d.scope().parentRunId())
                    && parentNodeId.equals(d.parentNodeId())).forEach(d -> {
                var lease = stopChildAdmission(d.scope().runId(), terminal);
                if (lease != null) lease.tryEnd();
            });
        }
        private synchronized RunLease stopChildAdmission(String runId, String terminal) {
            var lease = leases.get(runId);
            if (lease == null) {
                returnedBeforeEntry.add(runId);
            } else {
                lease.requestClose(terminal, "CHILD_DELEGATE_RETURN_V1");
            }
            return lease;
        }
        private void afterChildren(WorkflowRunScope parent, String nodeId, Runnable endNode) {
            var children = definitions.values().stream().filter(d -> parent.runId().equals(d.scope().parentRunId())
                    && nodeId.equals(d.parentNodeId())).map(d -> leases.get(d.scope().runId()))
                    .filter(java.util.Objects::nonNull).map(l -> l.closed).toArray(java.util.concurrent.CompletableFuture[]::new);
            if (children.length == 0) endNode.run();
            else java.util.concurrent.CompletableFuture.allOf(children).thenRun(endNode);
        }
        private final Map<String, Span> nodeSpans = new ConcurrentHashMap<>();
        private final Map<String, String> nodeExecutions = new ConcurrentHashMap<>();
        ExecutionTrace(WorkflowRequestContext request, Map<String, WorkflowPlanCompiler.RunDefinition> definitions) {
            this.request = request;
            this.definitions = definitions;
            var upstream = com.bankdemo.jiuwen.result.meter.TrustedExecution.currentP05Request();
            var parent = Span.fromContext(request.observationContext()).getSpanContext();
            this.inputRequest = upstream != null && parent.isValid()
                    && request.sessionId().equals(upstream.sessionId())
                    && request.inputTurnId().equals(upstream.turnId())
                    && parent.getTraceId().equals(upstream.traceId())
                    && upstream.requestId() != null
                    && upstream.requestId().matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}") ? upstream : null;
            var actualAgent=com.bankdemo.jiuwen.result.meter.TrustedExecution.currentAgent();
            this.inputAgent=inputRequest!=null&&actualAgent!=null
                    &&request.sessionId().equals(actualAgent.sessionId())&&request.inputTurnId().equals(actualAgent.inputTurnId())
                    &&actualAgent.agentId()!=null&&!actualAgent.agentId().isBlank()
                    &&actualAgent.executionId()!=null&&!actualAgent.executionId().isBlank()?actualAgent:null;
        }
        private synchronized RunLease enterRun(WorkflowRunScope scope) {
            if (finishStarted || returnedBeforeEntry.contains(scope.runId())) return null;
            var existing = leases.get(scope.runId());
            if (existing != null) return existing.entered() ? existing : null;
            var definition = definitions.get(scope.runId());
            Context parent = request.observationContext();
            if (scope.parentRunId() != null) {
                Span actualParent = nodeSpans.get(scope.parentRunId() + ":" + definition.parentNodeId());
                if (actualParent == null) throw new IllegalStateException("CHILD_PARENT_EXECUTION_MISSING");
                parent = parent.with(actualParent); // Builder-local SDK handle; never changes the external request context.
            }
            var builder = tracer.spanBuilder("graph.run").setParent(parent)
                    .setAttribute("ai.span.kind", "GRAPH_RUN")
                    .setAttribute("agent.layer", "L2")
                    .setAttribute("graph.id", definition.plan().graphId())
                    .setAttribute("graph.run.id", scope.runId())
                    .setAttribute("graph.definition", new String(WorkflowDefinitionExporter.canonicalBytes(definition.plan()), java.nio.charset.StandardCharsets.UTF_8))
                    .setAttribute("system.key", scope.systemKey()).setAttribute("session.id", scope.sessionId())
                    .setAttribute("input.turn.id", scope.inputTurnId());
            if (scope.parentRunId() != null) {
                builder.setAttribute("graph.parent.run.id", scope.parentRunId());
                builder.setAttribute("graph.parent.node.execution.id", nodeExecutions.get(scope.parentRunId() + ":" + definition.parentNodeId()));
            }
            if (definition.plan().sampleOrigin() != null) builder.setAttribute("sample.origin", definition.plan().sampleOrigin());
            inputAttributes(builder, request);
            Span span = builder.startSpan();
            var lease = new RunLease(span);
            leases.put(scope.runId(), lease);
            return lease;
        }
        private Observation lateObservation() {
            // A late node still executes business; it cannot reuse an already settled run/source.
            org.slf4j.LoggerFactory.getLogger(ObservedGraphTracer.class).warn("WORKFLOW_GRAPH_LATE_NODE_OBSERVATION_DROPPED");
            var current = Context.current().with(Span.getInvalid()).makeCurrent();
            var p05 = com.bankdemo.jiuwen.result.meter.TrustedExecution.bindP05Request(
                    new com.bankdemo.jiuwen.result.meter.TrustedExecution.P05RequestContext(null,null,null,null));
            var agent = com.bankdemo.jiuwen.result.meter.TrustedExecution.bindAgent(
                    new com.bankdemo.jiuwen.result.meter.TrustedExecution.AgentExecutionIdentity(null,null,null,null));
            return new Observation() {
                private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
                public void finish(boolean success) { }
                public void close() {
                    if (!closed.compareAndSet(false,true)) return;
                    try { agent.close(); } catch(Exception ignored) { }
                    finally { try { p05.close(); } catch(Exception ignored) { }
                        finally { current.close(); } }
                }
            };
        }
        public Observation start(WorkflowRunScope scope, String nodeId, String executionId) {
            var lease = enterRun(scope);
            if (lease == null) return lateObservation();
            var builder = tracer.spanBuilder("graph.node." + nodeId).setParent(request.observationContext().with(lease.span))
                    .setAttribute("agent.layer", "L2")
                    .setAttribute("ai.span.kind", "GRAPH_NODE").setAttribute("graph.id", definitions.get(scope.runId()).plan().graphId())
                    .setAttribute("graph.run.id", scope.runId()).setAttribute("graph.node.id", nodeId)
                    .setAttribute("graph.node.execution.id", executionId).setAttribute("session.id", scope.sessionId())
                    .setAttribute("input.turn.id", scope.inputTurnId());
            inputAttributes(builder, request);
            Span span = builder.startSpan();
            nodeSpans.put(scope.runId() + ":" + nodeId, span);
            nodeExecutions.put(scope.runId() + ":" + nodeId, executionId);
            var current = OwnedSpanContexts.internalNode(Context.current(),span,tracer).makeCurrent();
            // Core invokes graph nodes on worker threads. Reuse only the server scope
            // captured before execution, and restore the worker's previous scope afterwards.
            boolean sameInput = request.systemKey().equals(scope.systemKey())
                    && request.producer().equals(scope.producer()) && request.sessionId().equals(scope.sessionId())
                    && request.inputTurnId().equals(scope.inputTurnId());
            var admitted = sameInput ? inputRequest : null;
            AutoCloseable inputScope;
            if (admitted != null) inputScope = com.bankdemo.jiuwen.result.meter.TrustedExecution.bindP05Request(admitted);
            else if (com.bankdemo.jiuwen.result.meter.TrustedExecution.currentP05Request() != null)
                // Missing identity contains no keys; never borrow an unrelated worker turn.
                inputScope = com.bankdemo.jiuwen.result.meter.TrustedExecution.bindP05Request(
                        new com.bankdemo.jiuwen.result.meter.TrustedExecution.P05RequestContext(null, null, null, null));
            else inputScope = () -> { };
            // Capture/rebind an existing admitted Agent identity only. Core Workflow services do not create one.
            var admittedAgent=admitted!=null?inputAgent:null;
            AutoCloseable agentScope;
            if(admittedAgent!=null)agentScope=com.bankdemo.jiuwen.result.meter.TrustedExecution.bindAgent(admittedAgent);
            else if(com.bankdemo.jiuwen.result.meter.TrustedExecution.currentAgent()!=null)
                // Empty observation scope masks a foreign worker identity; emits no Agent lifecycle/sample.
                agentScope=com.bankdemo.jiuwen.result.meter.TrustedExecution.bindAgent(
                        new com.bankdemo.jiuwen.result.meter.TrustedExecution.AgentExecutionIdentity(null,null,null,null));
            else agentScope=()->{};
            return new Observation() {
                private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
                private final java.util.concurrent.atomic.AtomicReference<Boolean> outcome = new java.util.concurrent.atomic.AtomicReference<>();
                public Span writableSpan() { return span; }
                public void finish(boolean success) { if (!closed.get() && outcome.compareAndSet(null, success)) span.setStatus(success ? StatusCode.OK : StatusCode.ERROR); }
                public void close() {
                    if (!closed.compareAndSet(false, true)) return;
                    boolean success = Boolean.TRUE.equals(outcome.get());
                    try { agentScope.close(); }
                    catch (Exception ignored) { /* observation must not replace the original node result */ }
                    finally {try { inputScope.close(); }catch(Exception ignored){}
                        finally { try { current.close(); } finally {
                            afterChildren(scope, nodeId, () -> {
                                span.end();
                                boolean end = definitions.get(scope.runId()).plan().nodes().stream()
                                        .anyMatch(n -> n.id().equals(nodeId) && n.kind() == WorkflowPlan.Kind.END);
                                lease.nodeEnded(success, end);
                            });
                        } }}
                }
            };
        }
        String traceId(String runId) {
            var lease = leases.get(runId);
            return lease != null ? lease.span.getSpanContext().getTraceId() : null;
        }
        private synchronized Map<String, RunLease> stopAdmission() {
            if (finishStarted) return Map.of();
            finishStarted = true;
            return new HashMap<>(leases);
        }
        void finish(Map<String,Boolean> outcomes) {
            stopAdmission().forEach((runId, lease) -> {
                var definition = definitions.get(runId);
                String state = definition.scope().parentRunId() == null
                        ? Boolean.TRUE.equals(outcomes.get(runId)) ? "COMPLETED" : "FAILED" : "UNKNOWN";
                lease.requestClose(state, "OUTER_FINISH_FALLBACK_V1");
                lease.tryEnd();
            });
        }
    }

    /** @return a tracer exporting to the collector, or {@code null} when unconfigured */
    public static ObservedGraphTracer open(String otlpEndpoint, String serviceName) {
        return open(otlpEndpoint, serviceName, 1.0);
    }

    public static ObservedGraphTracer open(String otlpEndpoint, String serviceName, double sampleRate) {
        requireSampleRate(sampleRate);
        if (otlpEndpoint == null || otlpEndpoint.isBlank()) {
            return null;
        }
        return open(otlpEndpoint, serviceName, sampleRate, WorkflowTraceSenderJournal.fromEnvironment());
    }

    static ObservedGraphTracer open(String otlpEndpoint, String serviceName, double sampleRate,
            WorkflowTraceSenderJournal journal) {
        var exporter = OtlpGrpcSpanExporter.builder().setEndpoint(otlpEndpoint)
                .setTimeout(10, TimeUnit.SECONDS);
        if (journal != null) {
            journal.configure(exporter, otlpEndpoint);
        }
        return withExporter(exporter.build(), serviceName, sampleRate);
    }

    static ObservedGraphTracer withExporter(io.opentelemetry.sdk.trace.export.SpanExporter exporter,
            String serviceName, double sampleRate) {
        requireSampleRate(sampleRate);
        SdkTracerProvider provider = SdkTracerProvider.builder()
                .setSampler(io.opentelemetry.sdk.trace.samplers.Sampler.parentBased(
                        io.opentelemetry.sdk.trace.samplers.Sampler.traceIdRatioBased(sampleRate)))
                .setResource(io.opentelemetry.sdk.resources.Resource.getDefault().merge(
                        io.opentelemetry.sdk.resources.Resource.builder()
                                .put("service.name", serviceName)
                                .put("producer.id", WorkflowBankApplication.PRODUCER).build()))
                .addSpanProcessor(BatchSpanProcessor.builder(exporter)
                        .setMaxExportBatchSize(64)
                        .build())
                .build();
        return new ObservedGraphTracer(provider, provider.get("bank-workflow", "1.0.0"));
    }

    private static void requireSampleRate(double value) {
        if (!Double.isFinite(value) || value < 0.0 || value > 1.0) throw new IllegalArgumentException("WORKFLOW_SAMPLE_RATE_INVALID");
    }

    /** Open handle of one GRAPH_RUN archive span. */
    public final class ArchiveSpan {
        private final Span span;

        private ArchiveSpan(WorkflowBankHandler.ResultBlueprint blueprint) {
            this.span = tracer.spanBuilder("graph.run")
                    .setAttribute("ai.span.kind", "GRAPH_RUN")
                    .setAttribute("graph.id", blueprint.graphId())
                    .setAttribute("graph.run.id", blueprint.runId())
                    // The full canonical definition leaves this JVM untruncated; the
                    // platform archive persists it for restart read-back.
                    .setAttribute("graph.definition", blueprint.canonicalDefinition())
                    .setAttribute("sample.origin",
                            blueprint.sampleOrigin() == null ? "" : blueprint.sampleOrigin())
                    .startSpan();
        }

        public void completed() {
            span.setAttribute("graph.run.state", "COMPLETED");
        }

        public void failed(RuntimeException failure) {
            span.setAttribute("graph.run.state", "FAILED");
            span.setStatus(StatusCode.ERROR);
        }

        public void endSpan() {
            span.end();
        }
    }

    /** Starts one GRAPH_RUN archive span; call endSpan on every path. */
    public ArchiveSpan archiveSpan(WorkflowBankHandler.ResultBlueprint blueprint) {
        return new ArchiveSpan(blueprint);
    }

    /** Flushes and shuts the provider down. */
    @Override
    public void close() {
        closeWithResults();
    }

    record CloseResult(boolean flushed, boolean shutdown) { }

    CloseResult closeWithResults() {
        if (agentTelemetry != null) agentTelemetry.close();
        if (provider == null) {
            return new CloseResult(false, false);
        }
        var flushed = provider.forceFlush().join(10, TimeUnit.SECONDS);
        var shutdown = provider.shutdown().join(10, TimeUnit.SECONDS);
        return new CloseResult(flushed.isSuccess(), shutdown.isSuccess());
    }

}
