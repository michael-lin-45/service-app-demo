package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.example.bankintent.agent.BankTools;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

/** Production compiler/pipeline/SQLite recovery. Only the external HTTP boundary is replaced. */
class WorkflowPublicationPipelineTest {
    @TempDir Path temp;
    private final ObjectMapper json = new ObjectMapper();

    private static WorkflowPlanCompiler compiler() {
        return new WorkflowPlanCompiler(name -> BankTools.BALANCE.equals(name) ? BankTools.balance()
                : BankTools.WEALTH_RECOMMEND.equals(name) ? BankTools.wealthRecommendation() : null,
                BankWorkflowPlans::require);
    }

    @Test void childExecutionsArePublishedUnderTheirOwnDefinitionAndRun() throws Exception {
        List<JsonNode> runs = new ArrayList<>();
        var publisher = new GraphPublisher((path, body) -> {
            if (path.endsWith("graph-runs")) runs.add(json.readTree(body));
            return GraphReplies.reply(path, body, 200);
        }, "mobile-bank-jiuwen-java", "mobile-bank-jiuwen-java-workflow");
        try (var pipeline = new WorkflowBankPipeline(temp.resolve("child.db"), publisher, WorkflowBankSessions::newSession)) {
            pipeline.handle(compiler(), BankWorkflowPlans.require(BankWorkflowPlans.WEALTH), Map.of("query", "低风险"));
        }
        assertThat(runs).hasSize(2);
        var parent = runs.stream().filter(row -> BankWorkflowPlans.WEALTH.equals(row.path("graphId").asText())).findFirst().orElseThrow();
        var child = runs.stream().filter(row -> BankWorkflowPlans.WEALTH_CATALOG_CHILD.equals(row.path("graphId").asText())).findFirst().orElseThrow();
        assertThat(parent.path("runId").asText()).isNotEqualTo(child.path("runId").asText());
        assertThat(nodeIds(parent)).containsExactly("start", "validate_risk", "recommend_catalog", "filter_risk", "format_products", "end");
        assertThat(nodeIds(child)).containsExactly("catalog-start", "recommend_wealth_tool", "normalize_products", "catalog-end");
        for (var run : runs) {
            var ids = nodeIds(run);
            for (var row : run.path("executions")) {
                if (!row.path("predecessorNodeId").isNull()) assertThat(ids).contains(row.path("predecessorNodeId").asText());
            }
        }
    }

    @Test void restartRetriesTheFrozenRunWithoutSupplyingRowsOrExecutingToolAgain() throws Exception {
        var count = new AtomicInteger();
        var actual = BankTools.balance();
        var observedTool = new LocalFunction(actual.getCard(), inputs -> {
            count.incrementAndGet();
            try { return actual.invoke(inputs); } catch (Exception error) { throw new IllegalStateException(error); }
        });
        var compiler = new WorkflowPlanCompiler(name -> observedTool);
        var file = temp.resolve("restart.db");
        List<String> firstRunBodies = new ArrayList<>();
        var unavailable = new GraphPublisher((path, body) -> {
            if (path.endsWith("graph-runs")) { firstRunBodies.add(new String(body, java.nio.charset.StandardCharsets.UTF_8)); return GraphReplies.reply(path, body, 503); }
            return GraphReplies.reply(path, body, 200);
        }, "bank", "owner");
        try (var pipeline = new WorkflowBankPipeline(file, unavailable, WorkflowBankSessions::newSession)) {
            pipeline.handle(compiler, BankWorkflowPlans.require(BankWorkflowPlans.BALANCE), Map.of("account", "工资卡"));
        }
        assertThat(count.get()).isEqualTo(1);
        assertThat(firstRunBodies).hasSize(1);
        List<String> retried = new ArrayList<>();
        var recovered = new GraphPublisher((path, body) -> {
            if (path.endsWith("graph-runs")) retried.add(new String(body, java.nio.charset.StandardCharsets.UTF_8));
            return GraphReplies.reply(path, body, 200);
        }, "bank", "owner");
        try (var pipeline = new WorkflowBankPipeline(file, recovered, () -> { throw new AssertionError("recovery must not create a Core session"); })) {
            pipeline.publishPending(compiler);
        }
        assertThat(retried).containsExactly(firstRunBodies.get(0));
        assertThat(count.get()).isEqualTo(1);
        try (var journal = new GraphEvidenceJournal(file)) { assertThat(journal.pending()).isEmpty(); }
    }

    @Test void oneSessionObjectKeepsItsIdentityAcrossCalls() {
        var session = WorkflowBankSessions.newSession();
        assertThat(session.sessionId()).isEqualTo(session.sessionId()).isEqualTo(session.getSessionId());
    }

    @Test void overlappingWealthRequestsKeepExecutionsAndFrozenIdentitySeparate() throws Exception {
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        var original = BankTools.wealthRecommendation();
        var compiler = new WorkflowPlanCompiler(name -> new LocalFunction(original.getCard(), inputs -> {
            try { barrier.await(5, java.util.concurrent.TimeUnit.SECONDS); return original.invoke(inputs); }
            catch (Exception failure) { throw new IllegalStateException(failure); }
        }), BankWorkflowPlans::require);
        var file = temp.resolve("parallel.db");
        List<JsonNode> delivered = java.util.Collections.synchronizedList(new ArrayList<>());
        try (var pipeline = new WorkflowBankPipeline(file, new GraphPublisher((path, body) -> {
            if (path.endsWith("graph-runs")) delivered.add(json.readTree(body));
            return GraphReplies.reply(path, body, 200);
        }, "bank", "owner"), WorkflowBankSessions::newSession)) {
            var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                var futures = new ArrayList<java.util.concurrent.Future<WorkflowBankHandler.Result>>();
                for (int i = 0; i < 2; i++) {
                    final int index = i;
                    futures.add(pool.submit(() -> pipeline.handle(compiler, BankWorkflowPlans.require(BankWorkflowPlans.WEALTH),
                            Map.of("query", "低风险"), new WorkflowRequestContext("bank", "owner", "session-" + index,
                                    "turn-" + index, io.opentelemetry.context.Context.root()))));
                }
                for (var future : futures) assertThat(future.get(15, java.util.concurrent.TimeUnit.SECONDS).output().getState())
                        .isEqualTo(com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED);
            } finally { pool.shutdownNow(); assertThat(pool.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue(); }
        }
        assertThat(delivered).hasSize(4);
        var executionIds = new java.util.HashSet<String>();
        try (var journal = new GraphEvidenceJournal(file)) {
            for (var run : delivered) {
                var entry = journal.find(run.path("graphId").asText(), run.path("contentHash").asText(), run.path("runId").asText());
                var evidence = json.readTree(journal.publication(entry).evidenceJson());
                assertThat(evidence.path("scope").path("inputTurnId").asText())
                        .isEqualTo(evidence.path("scope").path("sessionId").asText().replace("session-", "turn-"));
                for (var execution : run.path("executions")) assertThat(executionIds.add(execution.path("executionId").asText())).isTrue();
            }
        }
        assertThat(executionIds).hasSize(20);
    }

    @Test void failedRealWorkflowKeepsPartialEvidenceWithoutSendingASuccessFinal() throws Exception {
        List<JsonNode> runs = new ArrayList<>();
        var original = BankTools.wealthRecommendation();
        var compiler = new WorkflowPlanCompiler(name -> new LocalFunction(original.getCard(), inputs -> {
            throw new IllegalStateException("FIXED_TOOL_FAILURE");
        }), BankWorkflowPlans::require);
        var file = temp.resolve("failed.db");
        try (var pipeline = new WorkflowBankPipeline(file, new GraphPublisher((path, body) -> {
            if (path.endsWith("graph-runs")) runs.add(json.readTree(body));
            return GraphReplies.reply(path, body, 200);
        }, "bank", "owner"), WorkflowBankSessions::newSession)) {
            assertThatThrownBy(() -> pipeline.handle(compiler, BankWorkflowPlans.require(BankWorkflowPlans.WEALTH), Map.of("query", "固定只读请求")))
                    .isInstanceOf(RuntimeException.class);
        }
        assertThat(runs).hasSize(2);
        for (var run : runs) {
            assertThat(run.hasNonNull("finishedAt")).isFalse();
            assertThat(run.hasNonNull("totalSteps")).isFalse();
            try (var journal = new GraphEvidenceJournal(file)) {
                var entry = journal.find(run.path("graphId").asText(), run.path("contentHash").asText(), run.path("runId").asText());
                var provenance = json.readTree(journal.publication(entry).evidenceJson());
                assertThat(provenance.path("runOutcome").asText()).isEqualTo("FAILED");
                assertThat(provenance.path("finishedAt").asText()).isNotBlank();
            }
        }
    }

    @Test void balanceToolExceptionCannotBecomeACompletedWorkflowThroughTheCoreErrorEnvelope() throws Exception {
        var original = BankTools.balance();
        var compiler = new WorkflowPlanCompiler(name -> new LocalFunction(original.getCard(), inputs -> {
            throw new IllegalStateException("FIXED_BALANCE_TOOL_FAILURE");
        }));
        List<JsonNode> runs = new ArrayList<>();
        try (var pipeline = new WorkflowBankPipeline(temp.resolve("balance-error.db"), new GraphPublisher((path, body) -> {
            if (path.endsWith("graph-runs")) runs.add(json.readTree(body));
            return GraphReplies.reply(path, body, 200);
        }, "bank", "owner"), WorkflowBankSessions::newSession)) {
            assertThatThrownBy(() -> pipeline.handle(compiler, BankWorkflowPlans.require(BankWorkflowPlans.BALANCE), Map.of("account", "工资卡")))
                    .isInstanceOf(RuntimeException.class);
        }
        assertThat(runs).hasSize(1);
        assertThat(runs.get(0).hasNonNull("finishedAt")).isFalse();
        assertThat(nodeIds(runs.get(0))).doesNotContain("format_balance", "end");
    }

    private static List<String> nodeIds(JsonNode run) {
        List<String> result = new ArrayList<>();
        run.path("executions").forEach(row -> result.add(row.path("nodeId").asText()));
        return result;
    }
}
