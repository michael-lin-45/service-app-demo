package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.*;
import com.openjiuwen.example.bankintent.agent.BankTools;
import io.opentelemetry.context.Context;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class WorkflowInputBoundaryTest {
    @TempDir Path temp;

    @Test void oneAdmittedInputWithTwoTopLevelGraphsSettlesOneDurableTurn() throws Exception {
        List<com.fasterxml.jackson.databind.JsonNode> events = new ArrayList<>();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        SessionEventTransport transport = (id, producer, body) -> {
            try { events.add(mapper.readTree(body)); } catch (Exception invalid) { throw new IllegalStateException(invalid); }
            return new SessionEventTransport.DeliveryReceipt(SessionEventTransport.Disposition.ACCEPTED, id, null);
        };
        try (var outbox = new SessionEventOutbox(temp.resolve("input.db"), "owner", transport, Clock.systemUTC(), Duration.ZERO, Duration.ZERO);
             var pipeline = new WorkflowBankPipeline(temp.resolve("graph.db"), new GraphPublisher((path, body) -> GraphReplies.reply(path, body, 200), "bank", "owner"), WorkflowBankSessions::newSession)) {
            var factory = new InputTurnBoundaryFactory("owner", outbox, Clock.systemUTC());
            var input = WorkflowInputBoundary.open(factory, "bank", "owner", "same-session", "查询余额并推荐理财", Context.root());
            assertThat(input.request().transferResultCapture()).isNull();
            var compiler = new WorkflowPlanCompiler(BankWorkflowTools::resolve, BankWorkflowPlans::require);
            var balance = pipeline.handle(compiler, BankWorkflowPlans.require(BankWorkflowPlans.BALANCE), Map.of("account", "工资卡"), input.request());
            var wealth = pipeline.handle(compiler, BankWorkflowPlans.require(BankWorkflowPlans.WEALTH), Map.of("query", "低风险"), input.request());
            assertThat(balance.runId()).isNotEqualTo(wealth.runId());
            input.complete("演示余额与理财查询已完成");
            input.complete("same caller retry must reuse frozen bytes");
            assertThat(outbox.pendingCount()).isEqualTo(1);
            assertThat(outbox.retryPending(true, 10)).isEqualTo(1);
            assertThat(events).hasSize(1);
            var event = events.get(0);
            assertThat(event.path("session_id").asText()).isEqualTo("same-session");
            assertThat(event.path("turn_id").asText()).isEqualTo(input.request().inputTurnId());
            assertThat(event.path("event_type").asText()).isEqualTo("TURN_COMPLETED");
            assertThat(event.path("schema_version").asText()).isEqualTo("1.1");
            assertThat(event.path("event_id").asText()).matches("[0-9a-f]{64}");
            assertThat(event.path("safe_projection").has("business_result_state")).isFalse();
        }
    }

    @Test void enabledCaptureUsesTheSameServeRequestForOpenAndOwnedOutboxProjection() throws Exception {
        List<com.fasterxml.jackson.databind.JsonNode> events = new ArrayList<>();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        SessionEventTransport transport = (id, producer, body) -> {
            try { events.add(mapper.readTree(body)); } catch (Exception invalid) { throw new IllegalStateException(invalid); }
            return new SessionEventTransport.DeliveryReceipt(SessionEventTransport.Disposition.ACCEPTED, id, null);
        };
        try (var outbox = new SessionEventOutbox(temp.resolve("capture.db"), WorkflowBankApplication.PRODUCER,
                     transport, Clock.systemUTC(), Duration.ZERO, Duration.ZERO);
             var pipeline = new WorkflowBankPipeline(temp.resolve("capture-graph.db"),
                     new GraphPublisher((path, body) -> GraphReplies.reply(path, body, 200),
                             WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER),
                     WorkflowBankSessions::newSession)) {
            var compiler = new WorkflowPlanCompiler(BankWorkflowTools::resolve, BankWorkflowPlans::require);
            for (boolean owned : List.of(false, true)) {
                String session = owned ? "capture-owned-session" : "capture-open-session";
                String message = "给演示收款人转账 1 元";
                var factory = WorkflowBankChatController.inputFactory(owned, true, outbox);
                var input = owned
                        ? WorkflowInputBoundary.openOwned(factory, WorkflowBankApplication.SYSTEM_KEY,
                                WorkflowBankApplication.PRODUCER, session, message,
                                Context.root(), null, true)
                        : WorkflowInputBoundary.open(factory, WorkflowBankApplication.SYSTEM_KEY,
                                WorkflowBankApplication.PRODUCER, session, message,
                                Context.root(), null, true);
                assertThat(input.serveRequest().getBusinessResultCapture())
                        .isSameAs(input.request().transferResultCapture().sdkCapture());

                var result = pipeline.handle(compiler, BankWorkflowPlans.require(BankWorkflowPlans.TRANSFER),
                        Map.of("recipient", "演示收款人", "amount", "1"), input.request());
                assertThat(result.output().getState()).isEqualTo(com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED);
                assertThat(input.request().transferResultCapture().projection().state()).isEqualTo("AVAILABLE");
                assertThat(input.request().transferResultCapture().projection().operations()).hasSize(1);
                input.settleDurably(WorkflowInputBoundary.completed(session, "演示转账完成"));
                assertThat(outbox.retryPending(true, 10)).isEqualTo(1);
            }

            var empty = WorkflowInputBoundary.open(WorkflowBankChatController.inputFactory(false, true, outbox),
                    WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER,
                    "capture-empty-session", "无工具结果", Context.root(), null, true);
            empty.settleDurably(WorkflowInputBoundary.completed("capture-empty-session", "无工具结果"));
            assertThat(outbox.retryPending(true, 10)).isEqualTo(1);
        }

        assertThat(events).hasSize(3);
        for (int index = 0; index < 2; index++) {
            var event = events.get(index);
            var safeProjection = event.path("safe_projection");
            assertThat(safeProjection.path("business_result_state").asText()).isEqualTo("AVAILABLE");
            var projection = safeProjection.path("business_result");
            assertThat(projection.path("scope").asText()).isEqualTo("DEMO");
            assertThat(projection.path("summary").asText()).isEqualTo("COMPLETED");
            assertThat(projection.path("operations").isArray()).isTrue();
            assertThat(projection.path("operations").size()).isEqualTo(1);
            assertThat(projection.path("operations").get(0).path("tool_call_id").asText())
                    .isEqualTo("workflow:" + event.path("turn_id").asText() + ":execute_transfer");
            assertThat(projection.path("operations").get(0).path("tool_name").asText()).isEqualTo("execute_transfer");
            assertThat(projection.path("operations").get(0).path("outcome").asText()).isEqualTo("COMPLETED");
        }
        assertThat(events.get(2).path("safe_projection").path("business_result_state").asText())
                .isEqualTo("WAITING_SOURCE");
    }
}
