/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WorkflowBusinessResultCaptureTest {

    @Test
    void claimsExecutionBeforeCountingAttemptsAndKeepsActualReturnTime() {
        var capture = WorkflowBusinessResultCapture.create("turn-capture-1");
        Instant returnedAt = Instant.parse("2026-11-19T00:01:02Z");

        var first = capture.recordToolResult("execute_transfer", "execute_transfer", "wfexec-1",
                envelope(0, transferResult()), returnedAt).orElseThrow();
        assertThat(first.attempt()).isEqualTo(1);
        assertThat(first.resultReturnedAtUtc()).isEqualTo(returnedAt);
        assertThat(first.receiptKind()).isEqualTo("DEMO_SIMULATION_RESULT");
        assertThat(first.receipt()).containsEntry("amount", new BigDecimal("12.50"))
                .containsEntry("currency", "CNY").containsEntry("transferId", "TR-DEMO-0001")
                .doesNotContainKey("recipient");

        assertThat(capture.recordToolResult("execute_transfer", "execute_transfer", "wfexec-1",
                envelope(0, transferResult()), returnedAt)).isEmpty();

        var retry = capture.recordToolResult("execute_transfer", "execute_transfer", "wfexec-2",
                envelope(0, transferResult()), returnedAt.plusMillis(9)).orElseThrow();
        assertThat(retry.attempt()).isEqualTo(2);
        assertThat(retry.resultReturnedAtUtc()).isEqualTo(returnedAt.plusMillis(9));
        assertThat(capture.projection().operations()).extracting("attempt").containsExactly(1, 2);
    }

    @Test
    void capturesRealBalanceAndOnlyWhitelistedFields() {
        var capture = WorkflowBusinessResultCapture.create("turn-balance-1");
        var projected = capture.recordToolResult("query_balance", BankWorkflowPlans.BALANCE_TOOL, "wfexec-balance",
                envelope(0, Map.of("status", "COMPLETED", "account", "工资卡", "balance", 0.0, "currency", "CNY")),
                Instant.parse("2026-11-25T00:00:00Z")).orElseThrow();

        assertThat(projected.receiptKind()).isEqualTo("DEMO_QUERY_RESULT");
        assertThat(projected.receipt()).containsEntry("balance", 0.0).containsEntry("currency", "CNY")
                .doesNotContainKey("account");
        assertThat(capture.projection().state()).isEqualTo("AVAILABLE");
    }

    @Test
    void recommendationProjectionUsesTheObservedToolReturnAndRequiresItsExplicitOptIn() {
        Object recommendation = envelope(0, Map.of("status", "COMPLETED", "recommendations",
                List.of(Map.of("product", "产品甲", "risk", "R2", "annualRate", "2.1%"),
                        Map.of("product", "产品乙", "risk", "R3", "annualRate", "2.5%"))));
        var direct = WorkflowBusinessResultCapture.create("turn-rec-direct", true);
        assertThat(direct.recordToolResult("recommend_wealth_tool", BankWorkflowPlans.WEALTH_TOOL,
                "wfexec-rec-direct", recommendation, Instant.now())).isPresent();

        var disabled = WorkflowBusinessResultCapture.create("turn-rec-off");
        var disabledPlan = compiler(BankWorkflowPlans.WEALTH_TOOL, recommendation).compileObserved(
                wealthRecommendationPlan(), new WorkflowRunScope("run-rec-off", null, "bank", "owner",
                        "session-rec-off", "turn-rec-off", null), new EdgeTransferRegistry(),
                new ArrayList<>(), new ArrayList<>(), TestSessions.newSession(), new LinkedHashMap<>(),
                WorkflowExecutionObserver.NONE, disabled);
        assertThat(disabledPlan.execute(Map.of(), disabledPlan.planHash()).getState())
                .isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(disabled.projection().operations()).isEmpty();
        assertThat(disabled.projection().state()).isEqualTo("WAITING_SOURCE");

        var enabled = WorkflowBusinessResultCapture.create("turn-rec-on", true);
        var enabledPlan = compiler(BankWorkflowPlans.WEALTH_TOOL, recommendation).compileObserved(
                wealthRecommendationPlan(), new WorkflowRunScope("run-rec-on", null, "bank", "owner",
                        "session-rec-on", "turn-rec-on", null), new EdgeTransferRegistry(),
                new ArrayList<>(), new ArrayList<>(), TestSessions.newSession(), new LinkedHashMap<>(),
                WorkflowExecutionObserver.NONE, enabled);
        var enabledOutput = enabledPlan.execute(Map.of(), enabledPlan.planHash());
        assertThat(enabledOutput.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(enabled.projection().operations()).hasSize(1);
        var projected = enabled.projection().operations().get(0);
        assertThat(projected.toolCallId()).isEqualTo("workflow:turn-rec-on:recommend_wealth_tool");
        assertThat(projected.attempt()).isEqualTo(1);
        assertThat(projected.resultReturnedAtUtc()).isNotNull();
        assertThat(projected.receiptKind()).isEqualTo("DEMO_RECOMMENDATION_RESULT_V1");
        assertThat(projected.receipt()).containsExactlyEntriesOf(Map.of("recommendation_count", 2))
                .doesNotContainKey("recommendations");
    }

    @Test
    void productExplanationProjectionUsesTheActualRouterEvidenceAndDeduplicatesExecutionIdentity() {
        var capture = WorkflowBusinessResultCapture.create("turn-product-hit");
        Instant returnedAt = Instant.parse("2026-11-26T00:01:02Z");
        Object actualRouterOutput = productRouterOutput("稳利宝稳健版", "WLB-WJ", "doc-7", "src-v3");

        var first = capture.recordProductExplanation("select_product", "wfexec-product-1",
                actualRouterOutput, returnedAt).orElseThrow();
        assertThat(first.toolCallId()).isEqualTo("workflow:turn-product-hit:select_product");
        assertThat(first.attempt()).isEqualTo(1);
        assertThat(first.resultReturnedAtUtc()).isEqualTo(returnedAt);
        assertThat(first.receiptKind()).isEqualTo("DEMO_PRODUCT_EXPLANATION_RESULT_V1");
        assertThat(first.receipt()).containsOnlyKeys("product_code", "document_id", "source_version")
                .containsEntry("product_code", "WLB-WJ")
                .containsEntry("document_id", "doc-7")
                .containsEntry("source_version", "src-v3");

        assertThat(capture.recordProductExplanation("select_product", "wfexec-product-1",
                actualRouterOutput, returnedAt)).isEmpty();
        var retry = capture.recordProductExplanation("select_product", "wfexec-product-2",
                actualRouterOutput, returnedAt.plusMillis(9)).orElseThrow();
        assertThat(retry.attempt()).isEqualTo(2);
        assertThat(capture.projection().operations()).extracting("attempt").containsExactly(1, 2);
    }

    @Test
    void productExplanationDoesNotCreateReceiptsForEmptyWaitingErrorOrMismatchedEvidence() {
        var capture = WorkflowBusinessResultCapture.create("turn-product-negative");
        Instant returnedAt = Instant.parse("2026-11-26T00:02:03Z");
        assertThat(capture.recordProductExplanation("select_product", "wfexec-empty",
                productRouterEnvelope(Map.of("status", "NO_DATA", "product", "稳利宝稳健版",
                        "sourceTool", "shared_product_knowledge", "ragEvidence", evidence("EMPTY", "EMPTY", "NONE", List.of()))),
                returnedAt)).isEmpty();
        assertThat(capture.recordProductExplanation("select_product", "wfexec-waiting",
                productRouterEnvelope(Map.of("status", "WAITING_SOURCE", "product", "稳利宝稳健版",
                        "sourceTool", "shared_product_knowledge")), returnedAt)).isEmpty();
        assertThat(capture.recordProductExplanation("select_product", "wfexec-error",
                productRouterEnvelope(Map.of("status", "WAITING_SOURCE", "product", "稳利宝稳健版",
                        "sourceTool", "shared_product_knowledge",
                        "ragEvidence", evidence("ERROR", "ERROR", "UNAVAILABLE", List.of()))), returnedAt)).isEmpty();
        assertThat(capture.recordProductExplanation("select_product", "wfexec-wrong-code",
                productRouterOutput("稳利宝稳健版", "OTHER", "doc-7", "src-v3"), returnedAt)).isEmpty();
        assertThat(capture.recordProductExplanation("select_product", "wfexec-unknown-product",
                productRouterOutput("未登记产品", "WLB-WJ", "doc-7", "src-v3"), returnedAt)).isEmpty();
        assertThat(capture.recordProductExplanation("format_product", "wfexec-wrong-node",
                productRouterOutput("稳利宝稳健版", "WLB-WJ", "doc-7", "src-v3"), returnedAt)).isEmpty();
        assertThat(capture.projection().state()).isEqualTo("WAITING_SOURCE");
        assertThat(capture.projection().operations()).isEmpty();
    }

    @Test
    void malformedEnvelopesAndNonTransferToolsRemainUnknown() {
        var capture = WorkflowBusinessResultCapture.create("turn-capture-2");
        Instant returnedAt = Instant.parse("2026-11-19T00:02:00Z");

        assertThat(capture.recordToolResult("execute_transfer", "execute_transfer", "wfexec-long",
                envelope(0L, transferResult()), returnedAt)).isEmpty();
        assertThat(capture.recordToolResult("execute_transfer", "execute_transfer", "wfexec-float",
                envelope(0.0, transferResult()), returnedAt)).isEmpty();
        assertThat(capture.recordToolResult("execute_transfer", "execute_transfer", "wfexec-string",
                envelope("0", transferResult()), returnedAt)).isEmpty();
        assertThat(capture.recordToolResult("execute_transfer", "execute_transfer", "wfexec-missing-data",
                Map.of("errCode", 0), returnedAt)).isEmpty();
        assertThat(capture.recordToolResult("recommend-wealth", "recommend_wealth", "wfexec-other",
                envelope(0, transferResult()), returnedAt)).isEmpty();

        assertThat(capture.projection().operations()).isEmpty();
        var valid = capture.recordToolResult("execute_transfer", "execute_transfer", "wfexec-valid",
                envelope(0, transferResult()), returnedAt).orElseThrow();
        assertThat(valid.attempt()).isEqualTo(5);
    }

    @Test
    void missingExecutionIdentityOrTimeDoesNotConsumeAnAttempt() {
        var capture = WorkflowBusinessResultCapture.create("turn-capture-3");
        Instant returnedAt = Instant.parse("2026-11-19T00:03:00Z");
        Object validEnvelope = envelope(0, transferResult());

        assertThat(capture.recordToolResult("execute_transfer", "execute_transfer", null,
                validEnvelope, returnedAt)).isEmpty();
        assertThat(capture.recordToolResult("execute_transfer", "execute_transfer", "wfexec-no-time",
                validEnvelope, null)).isEmpty();
        var valid = capture.recordToolResult("execute_transfer", "execute_transfer", "wfexec-present",
                validEnvelope, returnedAt).orElseThrow();
        assertThat(valid.attempt()).isEqualTo(1);
    }

    @Test
    void malformedEnvelopeDoesNotChangeTheWorkflowNodeVerdict() {
        var capture = WorkflowBusinessResultCapture.create("turn-capture-4");
        var compiler = compiler(envelope("0", transferResult()));
        var plan = transferPlan();
        var scope = new WorkflowRunScope("run-capture", null, "bank", "owner", "session-capture",
                "turn-capture-4", null);
        var compiled = compiler.compileObserved(plan, scope, new EdgeTransferRegistry(),
                new ArrayList<>(), new ArrayList<>(), TestSessions.newSession(), new LinkedHashMap<>(),
                WorkflowExecutionObserver.NONE, capture);

        var output = compiled.execute(Map.of(), compiled.planHash());

        assertThat(output.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(capture.projection().operations()).isEmpty();
    }

    @Test
    void failedToolReturnRemainsUnknownAndDoesNotCreateAReceipt() {
        var capture = WorkflowBusinessResultCapture.create("turn-capture-failed");
        var compiler = compiler(envelope(7, transferResult()));
        var plan = transferPlan();
        var scope = new WorkflowRunScope("run-capture-failed", null, "bank", "owner", "session-capture-failed",
                "turn-capture-failed", null);
        var compiled = compiler.compileObserved(plan, scope, new EdgeTransferRegistry(),
                new ArrayList<>(), new ArrayList<>(), TestSessions.newSession(), new LinkedHashMap<>(),
                WorkflowExecutionObserver.NONE, capture);

        var output = compiled.execute(Map.of(), compiled.planHash());

        assertThat(output.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(capture.projection().state()).isEqualTo("WAITING_SOURCE");
        assertThat(capture.projection().operations()).isEmpty();
    }

    @Test
    void compiledTransferProjectsTheCoreToolReturnAfterSuccessfulExecution() {
        var capture = WorkflowBusinessResultCapture.create("turn-capture-valid");
        var compiler = compiler(transferResult());
        var plan = transferPlan();
        var scope = new WorkflowRunScope("run-capture-valid", null, "bank", "owner", "session-capture-valid",
                "turn-capture-valid", null);
        var compiled = compiler.compileObserved(plan, scope, new EdgeTransferRegistry(),
                new ArrayList<>(), new ArrayList<>(), TestSessions.newSession(), new LinkedHashMap<>(),
                WorkflowExecutionObserver.NONE, capture);

        var output = compiled.execute(Map.of(), compiled.planHash());

        assertThat(output.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(capture.projection().operations()).hasSize(1).allSatisfy(result -> {
            assertThat(result.toolCallId()).isEqualTo("workflow:turn-capture-valid:execute_transfer");
            assertThat(result.attempt()).isEqualTo(1);
            assertThat(result.resultReturnedAtUtc()).isNotNull();
            assertThat(result.receipt()).doesNotContainKey("recipient");
        });
    }

    private static WorkflowPlanCompiler compiler(Object output) {
        return compiler("execute_transfer", output);
    }

    private static WorkflowPlanCompiler compiler(String toolName, Object output) {
        ToolCard card = ToolCard.builder().name(toolName).description("test bank tool")
                .inputParams(Map.of("type", "object", "properties", Map.of())).build();
        var tool = new LocalFunction(card, ignored -> output);
        return new WorkflowPlanCompiler(name -> tool);
    }

    private static WorkflowPlan transferPlan() {
        return WorkflowPlan.builder().graphId("capture.transfer.test")
                .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START))
                .node(WorkflowPlan.toolNode("execute_transfer", "execute_transfer"))
                .node(WorkflowPlan.endNode("end", Map.of("result", "${execute_transfer}")))
                .edge("start", "execute_transfer").edge("execute_transfer", "end").build();
    }

    private static WorkflowPlan wealthRecommendationPlan() {
        return WorkflowPlan.builder().graphId("capture.wealth.test")
                .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START))
                .node(WorkflowPlan.toolNode("recommend_wealth_tool", BankWorkflowPlans.WEALTH_TOOL))
                .node(WorkflowPlan.endNode("end", Map.of("result", "${recommend_wealth_tool}")))
                .edge("start", "recommend_wealth_tool").edge("recommend_wealth_tool", "end").build();
    }

    private static Map<String, Object> transferResult() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("status", "COMPLETED");
        result.put("amount", new BigDecimal("12.50"));
        result.put("currency", "CNY");
        result.put("transferId", "TR-DEMO-0001");
        result.put("recipient", "private-recipient");
        return result;
    }

    private static Map<String, Object> envelope(Object errCode, Object data) {
        return Map.of("errCode", errCode, "data", data);
    }

    private static Map<String, Object> productRouterOutput(String product, String productCode,
            String documentId, String sourceVersion) {
        return productRouterEnvelope(Map.of("status", "COMPLETED", "product", product,
                "sourceTool", "shared_product_knowledge",
                "message", "raw knowledge text must not enter the receipt",
                "ragEvidence", evidence("HIT", "HIT", "RAG_KNOWLEDGE_BASE",
                        List.of(Map.of("documentId", documentId, "productCode", productCode,
                                "sourceVersion", sourceVersion)))));
    }

    private static Map<String, Object> productRouterEnvelope(Map<String, Object> data) {
        return Map.of("classification", "READY", "sharedResult", envelope(0, data));
    }

    private static Map<String, Object> evidence(String retrieval, String business, String source,
            List<Map<String, String>> references) {
        return Map.of("retrievalOutcome", retrieval, "businessOutcome", business,
                "knowledgeVersion", "kb-v8", "evidenceSource", source, "references", references);
    }

}
