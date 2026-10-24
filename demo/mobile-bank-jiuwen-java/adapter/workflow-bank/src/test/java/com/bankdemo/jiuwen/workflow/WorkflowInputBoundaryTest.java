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
            var compiler = new WorkflowPlanCompiler(name -> BankTools.BALANCE.equals(name) ? BankTools.balance() : BankTools.wealthRecommendation(), BankWorkflowPlans::require);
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
        }
    }
}
