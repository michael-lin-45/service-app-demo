package com.bankdemo.jiuwen.workflow;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class GraphPublisherHttpRecoveryTest {
    @TempDir Path temp;

    @Test void lostAckReplaysExactBodiesAndSavesAuthoritativeRevision() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<byte[]> bodies = java.util.Collections.synchronizedList(new ArrayList<>());
        AtomicInteger attempts = new AtomicInteger();
        var plan = BankWorkflowPlans.require(BankWorkflowPlans.BALANCE);
        server.createContext("/api/v1/graph-topologies", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] response = ("{\"revision\":17,\"contentHash\":\"" + WorkflowDefinitionExporter.planHash(plan) + "\",\"created\":false}").getBytes();
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.createContext("/api/v1/graph-runs", exchange -> {
            bodies.add(exchange.getRequestBody().readAllBytes());
            if (attempts.incrementAndGet() == 1) { exchange.close(); return; } // persisted remotely; ACK lost
            byte[] response = "{\"accepted\":true}".getBytes();
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        var file = temp.resolve("http.db");
        var publisher = new GraphPublisher("http://127.0.0.1:" + server.getAddress().getPort(), "test-token", "bank", "owner");
        try {
            try (var journal = new GraphEvidenceJournal(file)) {
                var entry = publisher.freeze(plan, journal, "run-ack", java.time.Instant.now(),
                        List.of(Map.of("executionId", "real-execution", "nodeId", "start", "index", 0)));
                publisher.publishFrozen(journal, entry);
            }
            try (var reopened = new GraphEvidenceJournal(file)) {
                for (var entry : reopened.pending()) publisher.publishFrozen(reopened, entry);
                assertThat(reopened.pending()).isEmpty();
            }
            assertThat(bodies).hasSize(2);
            assertThat(bodies.get(1)).isEqualTo(bodies.get(0));
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file);
                 var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT revision FROM wf_graph_journal")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isEqualTo(17);
            }
        } finally { server.stop(0); }
    }

    @Test void metadataOnlyLegacyEntryNeverCallsNetworkOrCreatesExecutions() throws Exception {
        var calls = new AtomicInteger();
        var publisher = new GraphPublisher((path, body) -> { calls.incrementAndGet(); return GraphReplies.reply(path, body, 200); }, "bank", "owner");
        var plan = BankWorkflowPlans.require(BankWorkflowPlans.BALANCE);
        try (var journal = new GraphEvidenceJournal(temp.resolve("legacy.db"))) {
            var entry = journal.freeze(plan.graphId(), WorkflowDefinitionExporter.planHash(plan), 1, "old-run", java.time.Instant.now(), 3);
            assertThat(publisher.publishFrozen(journal, entry)).isEqualTo(GraphEvidenceJournal.State.PENDING);
            assertThat(journal.pending().get(0).lastError()).isEqualTo("EVIDENCE_MISSING");
            assertThat(calls.get()).isZero();
        }
    }

    @Test void wrongTopologyAckIdentityMustNotPublishRun() throws Exception {
        var runCalls = new AtomicInteger();
        var publisher = new GraphPublisher((path, body) -> {
            if (path.endsWith("graph-runs")) runCalls.incrementAndGet();
            return new GraphPublisher.Reply(200, "{\"revision\":99,\"contentHash\":\"wrong-hash\"}");
        }, "bank", "owner");
        try (var journal = new GraphEvidenceJournal(temp.resolve("ack.db"))) {
            var entry = publisher.freeze(BankWorkflowPlans.require(BankWorkflowPlans.BALANCE), journal,
                    "run-invalid", java.time.Instant.now(), List.of(Map.of("nodeId", "start")));
            assertThat(publisher.publishFrozen(journal, entry)).isEqualTo(GraphEvidenceJournal.State.PENDING);
            assertThat(journal.pending().get(0).lastError()).isEqualTo("TOPOLOGY_ACK_INVALID");
            assertThat(runCalls.get()).isZero();
        }
    }

    @Test void emptySuccessfulHttpResponseIsNotARunAcknowledgement() throws Exception {
        var publisher = new GraphPublisher((path, body) -> path.endsWith("graph-runs")
                ? new GraphPublisher.Reply(200, "{}") : GraphReplies.reply(path, body, 200), "bank", "owner");
        try (var journal = new GraphEvidenceJournal(temp.resolve("bad-run-ack.db"))) {
            var entry = publisher.freeze(BankWorkflowPlans.require(BankWorkflowPlans.BALANCE), journal,
                    "run-bad-ack", java.time.Instant.now(), List.of(Map.of("nodeId", "start")));
            assertThat(publisher.publishFrozen(journal, entry)).isEqualTo(GraphEvidenceJournal.State.PENDING);
            assertThat(journal.pending().get(0).lastError()).isEqualTo("RUN_ACK_INVALID");
        }
    }

    @Test void corruptFrozenBodyIsQuarantinedWithoutCallingNetwork() throws Exception {
        var calls = new AtomicInteger();
        var file = temp.resolve("corrupt.db");
        var publisher = new GraphPublisher((path, body) -> { calls.incrementAndGet(); return GraphReplies.reply(path, body, 200); }, "bank", "owner");
        try (var journal = new GraphEvidenceJournal(file)) {
            var entry = publisher.freeze(BankWorkflowPlans.require(BankWorkflowPlans.BALANCE), journal,
                    "run-corrupt", java.time.Instant.now(), List.of(Map.of("nodeId", "start")));
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file);
                 var statement = connection.createStatement()) {
                statement.executeUpdate("UPDATE wf_graph_journal SET run_json='{}'");
            }
            assertThat(publisher.publishFrozen(journal, entry)).isEqualTo(GraphEvidenceJournal.State.QUARANTINED);
            assertThat(calls.get()).isZero();
        }
    }

    @Test void lifecycleRetriesAndCloseStopsTheOwnedWorker() throws Exception {
        var runCalls = new AtomicInteger();
        var publisher = new GraphPublisher((path, body) -> {
            int status = path.endsWith("graph-runs") && runCalls.incrementAndGet() == 1 ? 503 : 200;
            return GraphReplies.reply(path, body, status);
        }, "bank", "owner");
        var file = temp.resolve("worker.db");
        try (var journal = new GraphEvidenceJournal(file)) {
            publisher.freeze(BankWorkflowPlans.require(BankWorkflowPlans.BALANCE), journal,
                    "run-worker", java.time.Instant.now(), List.of(Map.of("nodeId", "start")));
        }
        try (var pipeline = new WorkflowBankPipeline(file, publisher, () -> { throw new AssertionError("retry must not execute workflow"); })) {
            pipeline.startDelivery(java.time.Duration.ofMillis(25));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline && runCalls.get() < 2) Thread.sleep(10);
            assertThat(runCalls.get()).isEqualTo(2);
        }
        assertThat(Thread.getAllStackTraces().keySet()).noneMatch(thread -> thread.isAlive() && thread.getName().equals("workflow-graph-publisher"));
    }
}
