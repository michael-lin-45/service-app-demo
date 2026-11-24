/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.workflow.WorkflowOutput;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The production evidence pipeline of one chat request (review P1-1 wiring): observed
 * compilation produces real node evidence and one-time edge tokens; on completion the
 * run is frozen into the durable journal and published to the platform graph APIs.
 *
 * <p>Registry release happens on both the success and failure paths; a publish failure
 * leaves the entry PENDING in the journal (never silently dropped, never counted as
 * delivered). A graph topology publish response's revision is authoritative (79 §152)
 * and is written back into the journal entry.</p>
 */
public final class WorkflowBankPipeline implements AutoCloseable {

    private final EdgeTransferRegistry registry = new EdgeTransferRegistry();
    private final GraphEvidenceJournal journal;
    private final GraphPublisher publisher;
    private final java.util.function.Function<String, Object> sessionFactory;
    private final ObservedGraphTracer tracer;
    private final boolean publicationEnabled;
    private java.util.concurrent.ScheduledExecutorService deliveryWorker;
    private volatile boolean closed;

    public WorkflowBankPipeline(Path journalFile, GraphPublisher publisher,
            java.util.function.Supplier<Object> sessionSupplier) {
        this(journalFile, publisher, sessionSupplier, null);
    }

    public WorkflowBankPipeline(Path journalFile, GraphPublisher publisher,
            java.util.function.Supplier<Object> sessionSupplier, ObservedGraphTracer tracer) {
        this(journalFile, publisher, ignored -> sessionSupplier.get(), tracer, true);
    }

    private WorkflowBankPipeline(Path journalFile, GraphPublisher publisher,
            java.util.function.Function<String, Object> sessionFactory, ObservedGraphTracer tracer,
            boolean publicationEnabled) {
        Objects.requireNonNull(journalFile, "journalFile");
        this.journal = new GraphEvidenceJournal(journalFile);
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.sessionFactory = Objects.requireNonNull(sessionFactory, "sessionFactory");
        this.tracer = tracer;
        this.publicationEnabled = publicationEnabled;
    }

    /** Opens the default journal location under the module's own data directory. */
    public static WorkflowBankPipeline openDefault(String baseUrl, String ingestToken,
            String systemKey, String producer) throws Exception {
        return openDefault(baseUrl, ingestToken, systemKey, producer, null);
    }

    public static WorkflowBankPipeline openDefault(String baseUrl, String ingestToken,
            String systemKey, String producer, ObservedGraphTracer tracer) throws Exception {
        Path dir = Path.of(System.getProperty("workflow.bank.data.dir", "data"));
        return openManaged(baseUrl, ingestToken, systemKey, producer, tracer, dir, true);
    }

    public static WorkflowBankPipeline openManaged(String baseUrl, String ingestToken,
            String systemKey, String producer, ObservedGraphTracer tracer, Path dir, boolean deliveryEnabled) throws Exception {
        return openManaged(baseUrl, ingestToken, systemKey, producer, tracer, dir, deliveryEnabled, true);
    }

    public static WorkflowBankPipeline openManaged(String baseUrl, String ingestToken,
            String systemKey, String producer, ObservedGraphTracer tracer, Path dir,
            boolean deliveryEnabled, boolean publicationEnabled) throws Exception {
        Files.createDirectories(dir);
        var pipeline = new WorkflowBankPipeline(dir.resolve("wf-graph-journal.db"),
                new GraphPublisher(baseUrl, ingestToken, systemKey, producer),
                WorkflowBankSessions::newSession, tracer, publicationEnabled);
        if (deliveryEnabled) pipeline.startDelivery(java.time.Duration.ofSeconds(1));
        return pipeline;
    }

    EdgeTransferRegistry registry() {
        return registry;
    }

    /** Releases every run bucket belonging to one request (parent + child runs). */
    void releaseAll(String parentRunId) {
        registry.release(parentRunId);
    }

    /** Executes one plan through the workflow and publishes evidence when that owner is enabled. */
    public WorkflowBankHandler.Result handle(WorkflowPlanCompiler compiler, WorkflowPlan plan,
            Map<String, Object> businessInput) throws Exception {
        return handle(compiler, plan, businessInput, new WorkflowRequestContext(publisher.systemKey(), publisher.producer(),
                "wfsession-" + java.util.UUID.randomUUID(), "turn-" + java.util.UUID.randomUUID(), io.opentelemetry.context.Context.current()));
    }

    public WorkflowBankHandler.Result handle(WorkflowPlanCompiler compiler, WorkflowPlan plan,
            Map<String, Object> businessInput, WorkflowRequestContext request) throws Exception {
        if (closed) throw new IllegalStateException("PIPELINE_CLOSED");
        if (!publisher.systemKey().equals(request.systemKey()) || !publisher.producer().equals(request.producer())) {
            throw new IllegalArgumentException("REQUEST_OWNER_MISMATCH");
        }
        String runId = "wfrun-" + java.util.UUID.randomUUID();
        WorkflowRunScope scope = new WorkflowRunScope(runId, null,
                request.systemKey(), request.producer(), request.sessionId(), request.inputTurnId(), null);
        List<ObservedWorkflowNode.NodeEvidence> evidence = new ArrayList<>();
        List<EdgeTransferRegistry.Claim> claims = new ArrayList<>();
        Map<String, WorkflowPlanCompiler.RunDefinition> runs = new LinkedHashMap<>();
        var trace = tracer == null ? null : tracer.executionTrace(request, runs);
        boolean success = false;
        try {
            var compiled = compiler.compileObserved(plan, scope, registry, evidence, claims,
                    sessionFactory.apply(request.sessionId()), runs, trace == null ? WorkflowExecutionObserver.NONE : trace,
                    request.transferResultCapture());
            WorkflowOutput output = compiled.execute(businessInput, compiled.planHash());
            success = output.getState() == com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED;
            return new WorkflowBankHandler.Result(plan.graphId(), compiled.planHash(), runId, output);
        } finally {
            try {
                if (publicationEnabled) {
                    publish(runs, evidence, claims, trace, success);
                }
            } finally {
                if (trace != null) {
                    Map<String,Boolean> outcomes = new LinkedHashMap<>();
                    for (var run : runs.values()) {
                        var rows = evidence.stream().filter(row -> row.runId().equals(run.scope().runId())).toList();
                        outcomes.put(run.scope().runId(), completed(run, rows, success));
                    }
                    trace.finish(outcomes);
                }
                registry.releaseAll(runs.keySet());
                registry.release(runId);
            }
        }
    }

    private void publish(Map<String, WorkflowPlanCompiler.RunDefinition> runs,
            List<ObservedWorkflowNode.NodeEvidence> evidence, List<EdgeTransferRegistry.Claim> claims,
            ObservedGraphTracer.ExecutionTrace trace, boolean success) throws Exception {
        List<GraphEvidenceJournal.Entry> frozen = new ArrayList<>();
        for (var run : runs.values()) {
            var rows = evidence.stream().filter(row -> row.runId().equals(run.scope().runId())).toList();
            if (rows.isEmpty()) continue; // compiled does not mean executed
            Instant finishedAt = rows.stream().map(row -> Instant.parse(row.finishedAt())).max(Instant::compareTo).orElseThrow();
            List<Map<String, Object>> executions = new ArrayList<>();
            for (int i = 0; i < rows.size(); i++) {
                var row = rows.get(i);
                // Completion order is not causality. Only an accepted private handoff
                // that names both real executions may supply a predecessor.
                var inbound = claims.stream().filter(claim -> claim.accepted()
                        && row.runId().equals(claim.runId())
                        && row.executionId().equals(claim.toExecutionId())
                        && rows.stream().anyMatch(source -> source.executionId().equals(claim.fromExecutionId())))
                        .toList();
                if (inbound.size() > 1) throw new IllegalStateException("MULTIPLE_PREDECESSORS_UNSUPPORTED");
                Map<String, Object> execution = new LinkedHashMap<>();
                execution.put("executionId", row.executionId());
                execution.put("nodeId", row.nodeId());
                execution.put("predecessorNodeId", inbound.isEmpty() ? null : inbound.get(0).from());
                execution.put("index", i);
                executions.add(execution);
            }
            var original = run.scope();
            var frozenScope = new WorkflowRunScope(original.runId(), original.parentRunId(), original.systemKey(), original.producer(),
                    original.sessionId(), original.inputTurnId(), trace == null ? null : trace.traceId(original.runId()));
            String parentExecution = original.parentRunId() == null ? null : evidence.stream()
                    .filter(row -> original.parentRunId().equals(row.runId()) && run.parentNodeId().equals(row.nodeId()))
                    .map(ObservedWorkflowNode.NodeEvidence::executionId).findFirst().orElse(null);
            var provenance = new FrozenGraphPublication(frozenScope, run.plan().graphId(), WorkflowDefinitionExporter.planHash(run.plan()),
                    new String(WorkflowDefinitionExporter.canonicalBytes(run.plan()), java.nio.charset.StandardCharsets.UTF_8),
                    completed(run, rows, success) ? "COMPLETED" : "FAILED",
                    parentExecution, finishedAt.toString(), rows,
                    claims.stream().filter(claim -> original.runId().equals(claim.runId())).toList());
            frozen.add(publisher.freeze(run.plan(), journal, run.scope().runId(), finishedAt, executions,
                    new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(provenance)));
        }
        // Persist every observed run before the first network request.
        for (var entry : frozen) publisher.publishFrozen(journal, entry);
    }

    private static boolean completed(WorkflowPlanCompiler.RunDefinition run,
            List<ObservedWorkflowNode.NodeEvidence> rows, boolean rootCompleted) {
        return (run.scope().parentRunId() != null || rootCompleted)
                && rows.stream().anyMatch(row -> WorkflowPlan.Kind.END.name().equals(row.kind()))
                && rows.stream().allMatch(ObservedWorkflowNode.NodeEvidence::success);
    }

    /** Re-publishes anything still pending from an earlier crash or network failure. */
    public void publishPending(WorkflowPlanCompiler compiler) {
        if (!publicationEnabled) return;
        for (GraphEvidenceJournal.Entry entry : journal.pending()) {
            publisher.publishFrozen(journal, entry);
        }
    }

    public synchronized void startDelivery(java.time.Duration interval) {
        if (closed) throw new IllegalStateException("PIPELINE_CLOSED");
        if (!publicationEnabled) throw new IllegalStateException("GRAPH_PUBLICATION_DISABLED");
        if (interval == null || interval.toMillis() < 10) throw new IllegalArgumentException("RETRY_INTERVAL_INVALID");
        if (deliveryWorker != null) return;
        deliveryWorker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(task -> {
            Thread worker = new Thread(task, "workflow-graph-publisher");
            worker.setDaemon(true);
            return worker;
        });
        deliveryWorker.scheduleWithFixedDelay(() -> {
            try {
                for (var entry : journal.due(Instant.now(), 25)) {
                    if (closed || Thread.currentThread().isInterrupted()) break;
                    publisher.publishFrozen(journal, entry);
                }
            } catch (RuntimeException failure) {
                // Keep the worker alive. Do not log response bodies, tokens or business payloads.
                org.slf4j.LoggerFactory.getLogger(WorkflowBankPipeline.class).warn("GRAPH_DELIVERY_SCAN_FAILED");
            }
        }, 0, interval.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() throws Exception {
        closed = true;
        if (deliveryWorker != null) {
            deliveryWorker.shutdownNow();
            if (!deliveryWorker.awaitTermination(25, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IllegalStateException("DELIVERY_WORKER_STOP_TIMEOUT");
            }
        }
        journal.close();
    }

}
