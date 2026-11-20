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
        ToolCard card = ToolCard.builder().name("execute_transfer").description("test transfer tool")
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
}
