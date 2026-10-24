/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WF-10/11 deterministic legs: frozen finish metadata never changes, incomplete
 * evidence never publishes, ACK/retry/quarantine/409 identities behave per contract,
 * and a restarted publisher resumes pending entries from the journal.
 */
class GraphPublishContractTest {

    @TempDir
    Path temp;

    private static WorkflowPlan plan() {
        return BankWorkflowPlans.require(BankWorkflowPlans.BALANCE);
    }

    private static List<Map<String, Object>> executions(int steps) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < steps; i++) {
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("executionId", "ex-" + i);
            row.put("nodeId", "node-" + i);
            row.put("predecessorNodeId", i == 0 ? null : "node-" + (i - 1));
            row.put("index", i);
            rows.add(row);
        }
        return rows;
    }

    @Test
    void freezeIsIdempotentPerRunAndFrozenMetadataNeverChanges() throws Exception {
        try (GraphEvidenceJournal journal = new GraphEvidenceJournal(temp.resolve("j1.db"))) {
            Instant first = Instant.parse("2026-10-24T01:00:00Z");
            String hash = WorkflowDefinitionExporter.planHash(plan());
            GraphEvidenceJournal.Entry frozen = journal.freeze(
                    plan().graphId(), hash, 1, "run-1", first, 3);
            // Delayed freeze attempt for the SAME run must not overwrite.
            GraphEvidenceJournal.Entry again = journal.freeze(
                    plan().graphId(), hash, 9, "run-1", Instant.parse("2026-10-24T09:00:00Z"), 99);
            assertThat(again.frozenFinishedAt()).isEqualTo(first);
            assertThat(again.runId()).isEqualTo("run-1");
            assertThat(again.totalSteps()).isEqualTo(3);
            assertThat(again.state()).isEqualTo(GraphEvidenceJournal.State.PENDING);
            assertThat(frozen).isEqualTo(again);
            // A second run of the same graph version gets its own frozen entry.
            GraphEvidenceJournal.Entry run2 = journal.freeze(
                    plan().graphId(), hash, 1, "run-2", Instant.parse("2026-10-24T02:00:00Z"), 3);
            assertThat(run2.runId()).isEqualTo("run-2");
            assertThat(journal.find(plan().graphId(), hash, "run-1")).isNotNull();
            assertThat(journal.find(plan().graphId(), hash, "run-2")).isNotNull();
        }
    }

    @Test
    void incompleteEvidenceNeverPublishesTheFinal() throws Exception {
        try (GraphEvidenceJournal journal = new GraphEvidenceJournal(temp.resolve("j2.db"))) {
            String hash = WorkflowDefinitionExporter.planHash(plan());
            journal.freeze(plan().graphId(), hash, 1, "run-1", Instant.now(), 3);
            GraphPublisher publisher = new GraphPublisher((path, body) -> {
                throw new AssertionError("must not be called with incomplete evidence");
            }, "mobile-bank-jiuwen-java", "mobile-bank-jiuwen-java-workflow");
            GraphEvidenceJournal.Entry entry = journal.pending().get(0);
            GraphEvidenceJournal.State state = publisher.publish(plan(), journal, entry, executions(2));
            assertThat(state).isEqualTo(GraphEvidenceJournal.State.PENDING);
            assertThat(journal.pending()).hasSize(1);
            assertThat(journal.pending().get(0).lastError()).isEqualTo("EVIDENCE_INCOMPLETE");
        }
    }

    @Test
    void ackRetryQuarantineAndConflictIdentityBehavePerContract() throws Exception {
        try (GraphEvidenceJournal journal = new GraphEvidenceJournal(temp.resolve("j3.db"))) {
            String hash = WorkflowDefinitionExporter.planHash(plan());
            GraphPublisher quarantine = new GraphPublisher((path, body) -> GraphReplies.reply(path, body, 401),
                    "s", "p");
            journal.freeze(plan().graphId(), hash, 1, "run-q", Instant.now(), 1);
            assertThat(quarantine.publish(plan(), journal, journal.pending().get(0), executions(1)))
                    .isEqualTo(GraphEvidenceJournal.State.QUARANTINED);
            assertThat(journal.pending()).isEmpty();

            GraphPublisher retry = new GraphPublisher((path, body) -> GraphReplies.reply(path, body, 503), "s", "p");
            journal.freeze(plan().graphId(), hash, 1, "run-r", Instant.now(), 1);
            assertThat(retry.publish(plan(), journal, journal.pending().get(0), executions(1)))
                    .isEqualTo(GraphEvidenceJournal.State.PENDING);
            assertThat(journal.pending().get(0).attempts()).isEqualTo(1);

            List<String> paths = new ArrayList<>();
            GraphPublisher ack = new GraphPublisher((path, body) -> {
                paths.add(path);
                return GraphReplies.reply(path, body, 200);
            }, "s", "p");
            assertThat(ack.publish(plan(), journal, journal.pending().get(0), executions(1)))
                    .isEqualTo(GraphEvidenceJournal.State.PUBLISHED);
            assertThat(paths).containsExactly("/api/v1/graph-topologies", "/api/v1/graph-runs");
            assertThat(journal.pending()).isEmpty();

            journal.freeze(plan().graphId(), hash, 1, "run-c", Instant.now(), 1);
            GraphPublisher conflict = new GraphPublisher((path, body) -> GraphReplies.reply(path, body,
                    path.endsWith("graph-runs") ? 409 : 200), "s", "p");
            assertThat(conflict.publish(plan(), journal, journal.pending().get(0), executions(1)))
                    .isEqualTo(GraphEvidenceJournal.State.CONFLICT);
            GraphEvidenceJournal.Entry kept = journal.find(plan().graphId(), hash, "run-c");
            assertThat(kept.runId()).isEqualTo("run-c");
            assertThat(kept.state()).isEqualTo(GraphEvidenceJournal.State.CONFLICT);
            assertThat(kept.lastError()).isEqualTo("RUN_409_CONTENT_CONFLICT");
        }
    }

    @Test
    void restartedPublisherResumesPendingFromTheJournal() throws Exception {
        Path file = temp.resolve("j4.db");
        List<String> calls = new ArrayList<>();
        try (GraphEvidenceJournal journal = new GraphEvidenceJournal(file)) {
            new GraphPublisher((path, body) -> { throw new AssertionError("freeze must precede network"); },
                    "mobile-bank-jiuwen-java", "mobile-bank-jiuwen-java-workflow")
                    .freeze(plan(), journal, "run-1", Instant.now(), executions(2));
        }
        // Crash: nothing delivered. A fresh publisher + reopened journal resumes.
        try (GraphEvidenceJournal reopened = new GraphEvidenceJournal(file)) {
            GraphPublisher publisher = new GraphPublisher((path, body) -> {
                calls.add(path);
                return GraphReplies.reply(path, body, 200);
            }, "mobile-bank-jiuwen-java", "mobile-bank-jiuwen-java-workflow");
            assertThat(reopened.pending()).hasSize(1);
            for (GraphEvidenceJournal.Entry entry : reopened.pending()) {
                publisher.publishFrozen(reopened, entry);
            }
            assertThat(calls).containsExactly("/api/v1/graph-topologies", "/api/v1/graph-runs");
            assertThat(reopened.pending()).isEmpty();
            assertThat(reopened.find(plan().graphId(), WorkflowDefinitionExporter.planHash(plan()), "run-1").state())
                    .isEqualTo(GraphEvidenceJournal.State.PUBLISHED);
        }
    }
}
