/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

/**
 * Reliable, idempotent graph publisher over the platform's graph APIs (Task 5).
 *
 * <p>Publish order: topology first, then the run. 200/201 ACKs; 409 keeps the
 * original identity (PUBLISHED_EXISTING - the run id is never exchanged); 401/403 and
 * deterministic 400/422 are quarantined without retry; network failures and 5xx stay
 * PENDING with the attempt counter bumped. All request bodies come from the frozen
 * journal entry and the plan-derived canonical definition - never from memory state
 * reconstructed after a crash.</p>
 */
public final class GraphPublisher {

    /** HTTP surface, injectable for tests. */
    public interface Transport {
        Reply post(String path, byte[] body) throws Exception;
    }

    public record Reply(int status, String body) { }

    private static final ObjectMapper JSON = new ObjectMapper();
    private final Transport transport;
    private final String systemKey;
    private final String producer;

    public String systemKey() { return systemKey; }

    public String producer() { return producer; }

    /** Real HTTP transport against the platform ingest endpoints. */
    public GraphPublisher(String baseUrl, String ingestToken, String systemKey, String producer) {
        this(transport(baseUrl, ingestToken), systemKey, producer);
    }

    public GraphPublisher(Transport transport, String systemKey, String producer) {
        this.transport = Objects.requireNonNull(transport, "transport");
        this.systemKey = Objects.requireNonNull(systemKey, "systemKey");
        this.producer = Objects.requireNonNull(producer, "producer");
    }

    private static Transport transport(String baseUrl, String ingestToken) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        return (path, body) -> {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + ingestToken)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            // Read a bounded response; an untrusted peer cannot allocate an unlimited body.
            var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var stream = response.body()) {
                byte[] bytes = stream.readNBytes(16_385);
                if (bytes.length > 16_384) throw new IllegalStateException("RESPONSE_TOO_LARGE");
                return new Reply(response.statusCode(), new String(bytes, StandardCharsets.UTF_8));
            }
        };
    }

    /**
     * Publishes the frozen entry with the canonical definition and execution rows.
     *
     * @param executions actual executed entries in step order; the size must equal the
     *                   frozen {@code totalSteps}
     * @return the journal state after this attempt
     */
    public GraphEvidenceJournal.State publish(WorkflowPlan plan, GraphEvidenceJournal journal,
            GraphEvidenceJournal.Entry entry, List<Map<String, Object>> executions) throws Exception {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(journal, "journal");
        Objects.requireNonNull(entry, "entry");
        if (!plan.graphId().equals(entry.graphId())
                || !WorkflowDefinitionExporter.planHash(plan).equals(entry.contentHash())) {
            throw new IllegalArgumentException("PLAN_ENTRY_MISMATCH");
        }
        if (entry.state() != GraphEvidenceJournal.State.PENDING) {
            return entry.state();
        }
        if (executions == null || executions.size() != entry.totalSteps()) {
            // WF-10: an incomplete evidence set never publishes the final.
            journal.bumpAttempts(entry.graphId(), entry.contentHash(), entry.runId(), "EVIDENCE_INCOMPLETE");
            return GraphEvidenceJournal.State.PENDING;
        }
        freeze(plan, journal, entry.runId(), entry.frozenFinishedAt(), executions);
        return publishFrozen(journal, entry);
    }

    public GraphEvidenceJournal.Entry freeze(WorkflowPlan plan, GraphEvidenceJournal journal,
            String runId, Instant finishedAt, List<Map<String, Object>> executions) throws Exception {
        return freeze(plan, journal, runId, finishedAt, executions, "{}");
    }

    public GraphEvidenceJournal.Entry freeze(WorkflowPlan plan, GraphEvidenceJournal journal,
            String runId, Instant finishedAt, List<Map<String, Object>> executions, String evidenceJson) throws Exception {
        String hash = WorkflowDefinitionExporter.planHash(plan);
        var metadata = new GraphEvidenceJournal.Entry(plan.graphId(), hash, plan.revision(), runId,
                finishedAt, executions.size(), GraphEvidenceJournal.State.PENDING, 0, null);
        Map<String,Object> run = runBody(metadata, executions);
        if ("FAILED".equals(JSON.readTree(evidenceJson).path("runOutcome").asText())) {
            // The existing API has no failure-final vocabulary. Deliver the real partial
            // executions but do not let it infer that every other node was unexecuted.
            run.remove("finishedAt");
            run.remove("totalSteps");
        }
        return journal.freezePublication(plan.graphId(), hash, plan.revision(), runId, finishedAt,
                executions.size(), JSON.writeValueAsString(topologyBody(plan)),
                JSON.writeValueAsString(run), evidenceJson);
    }

    /** Recovery consumes only persisted requests, never the current plan or fresh executions. */
    public GraphEvidenceJournal.State publishFrozen(GraphEvidenceJournal journal, GraphEvidenceJournal.Entry entry) {
        GraphEvidenceJournal.Entry current = journal.find(entry.graphId(), entry.contentHash(), entry.runId());
        if (current == null) throw new IllegalArgumentException("ENTRY_MISSING");
        if (current.state() != GraphEvidenceJournal.State.PENDING) return current.state();
        GraphEvidenceJournal.Publication frozen;
        try { frozen = journal.publication(current); }
        catch (IllegalStateException corrupt) {
            journal.mark(entry.graphId(), entry.contentHash(), entry.runId(), GraphEvidenceJournal.State.QUARANTINED,
                    "FROZEN_PUBLICATION_CORRUPT");
            return GraphEvidenceJournal.State.QUARANTINED;
        }
        if (frozen == null) {
            journal.bumpAttempts(entry.graphId(), entry.contentHash(), entry.runId(), "EVIDENCE_MISSING");
            return GraphEvidenceJournal.State.PENDING;
        }
        try {
            Reply topology = transport.post("/api/v1/graph-topologies",
                    frozen.topologyJson().getBytes(StandardCharsets.UTF_8));
            int topologyStatus = topology.status();
            if (topologyStatus == 409) {
                journal.mark(entry.graphId(), entry.contentHash(), entry.runId(),
                        GraphEvidenceJournal.State.CONFLICT, "TOPOLOGY_409_CONTENT_CONFLICT");
                return GraphEvidenceJournal.State.CONFLICT;
            }
            if (topologyStatus != 200 && topologyStatus != 201) {
                return settleDeterministic(journal, entry, topologyStatus, "TOPOLOGY_HTTP_" + topologyStatus);
            }
            JsonNode ack;
            try { ack = JSON.readTree(topology.body()); }
            catch (Exception malformed) { ack = null; }
            if (ack == null || !ack.path("revision").isIntegralNumber() || ack.path("revision").asLong() <= 0
                    || !entry.contentHash().equals(ack.path("contentHash").asText())) {
                journal.bumpAttempts(entry.graphId(), entry.contentHash(), entry.runId(), "TOPOLOGY_ACK_INVALID");
                return GraphEvidenceJournal.State.PENDING;
            }
            journal.acceptRevision(entry, ack.path("revision").asLong());
            Reply runAck = transport.post("/api/v1/graph-runs", frozen.runJson().getBytes(StandardCharsets.UTF_8));
            int runStatus = runAck.status();
            if (runStatus == 200 || runStatus == 201) {
                JsonNode accepted;
                try { accepted = JSON.readTree(runAck.body()); }
                catch (Exception malformed) { accepted = null; }
                if (accepted == null || !accepted.path("accepted").isBoolean() || !accepted.path("accepted").asBoolean()) {
                    journal.bumpAttempts(entry.graphId(), entry.contentHash(), entry.runId(), "RUN_ACK_INVALID");
                    return GraphEvidenceJournal.State.PENDING;
                }
                journal.mark(entry.graphId(), entry.contentHash(), entry.runId(),
                        GraphEvidenceJournal.State.PUBLISHED, null);
                return GraphEvidenceJournal.State.PUBLISHED;
            }
            if (runStatus == 409) {
                // A 409 from the graph-run API is always a REAL content conflict (the
                // identical replay returns 200): park it for manual resolution without
                // exchanging the run id and never report it as delivered.
                journal.mark(entry.graphId(), entry.contentHash(), entry.runId(),
                        GraphEvidenceJournal.State.CONFLICT, "RUN_409_CONTENT_CONFLICT");
                return GraphEvidenceJournal.State.CONFLICT;
            }
            return settleDeterministic(journal, entry, runStatus, "RUN_HTTP_" + runStatus);
        } catch (Exception retryable) {
            if (retryable instanceof InterruptedException) Thread.currentThread().interrupt();
            journal.bumpAttempts(entry.graphId(), entry.contentHash(), entry.runId(),
                    "NETWORK_FAILURE");
            return GraphEvidenceJournal.State.PENDING;
        }
    }

    private GraphEvidenceJournal.State settleDeterministic(GraphEvidenceJournal journal,
            GraphEvidenceJournal.Entry entry, int status, String code) {
        if (status == 401 || status == 403 || status == 400 || status == 422) {
            journal.mark(entry.graphId(), entry.contentHash(), entry.runId(),
                    GraphEvidenceJournal.State.QUARANTINED, code);
            return GraphEvidenceJournal.State.QUARANTINED;
        }
        journal.bumpAttempts(entry.graphId(), entry.contentHash(), entry.runId(), code);
        return GraphEvidenceJournal.State.PENDING;
    }

    private Map<String, Object> topologyBody(WorkflowPlan plan) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("systemKey", systemKey);
        body.put("graphId", plan.graphId());
        // The platform whitelist only accepts these two source values; the producer
        // identity travels through the authenticated system binding, not this field.
        body.put("source", "workflow_snapshot");
        body.put("definition", WorkflowDefinitionExporter.canonicalDefinition(plan));
        return body;
    }

    private Map<String, Object> runBody(GraphEvidenceJournal.Entry entry,
            List<Map<String, Object>> executions) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("systemKey", systemKey);
        body.put("graphId", entry.graphId());
        body.put("runId", entry.runId());
        body.put("contentHash", entry.contentHash());
        body.put("finishedAt", entry.frozenFinishedAt().toString());
        body.put("totalSteps", entry.totalSteps());
        body.put("executions", executions);
        return body;
    }

}
