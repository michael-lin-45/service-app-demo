package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.example.bankintent.agent.BankTools;
import io.opentelemetry.context.Context;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;
import static java.util.concurrent.CompletableFuture.completedFuture;

/** Model boundary is replaced; real ReActAgent, Workflow tools, compiler and durable pipeline execute. */
class WorkflowAgentHostTest {
    @TempDir Path temp;

    @AfterEach
    void clearAccountTruth() {
        AccountTestDatabase.clear();
    }

    private static AssistantMessage calls(String... names) {
        List<ToolCall> calls = new ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            calls.add(ToolCall.builder().id("call-" + i).name(names[i])
                    .arguments(names[i].equals("run_balance_workflow") ? "{\"account\":\"工资卡\"}" : "{\"query\":\"低风险\",\"risk\":\"R2\"}")
                    .index(i).build());
        }
        return AssistantMessage.builder().content("").toolCalls(calls).build();
    }

    @Test void modelReallyInvokesTwoReadonlyWorkflowsUnderOneAdmittedInput() throws Exception {
        var db = AccountTestDatabase.seed(temp, "20500.00");
        AccountTestDatabase.install(db);
        String expected = AccountTestDatabase.balance(db);
        Model model = mock(Model.class);
        when(model.invoke(org.mockito.ArgumentMatchers.<List<BaseMessage>>any(), any()))
                .thenReturn(completedFuture(calls("run_balance_workflow", "run_wealth_workflow")),
                        completedFuture(AssistantMessage.builder().content("invented balance 999999").build()));
        List<com.fasterxml.jackson.databind.JsonNode> runs = new ArrayList<>();
        try (var pipeline = pipeline("multi.db", runs)) {
            var host = new WorkflowAgentHost(pipeline, compiler(), () -> model);
            var result = host.execute("查余额再推荐低风险理财", request());
            assertThat(result.runs()).hasSize(2).extracting(WorkflowBankHandler.Result::planId)
                    .containsExactlyInAnyOrder(BankWorkflowPlans.BALANCE, BankWorkflowPlans.WEALTH);
            // 余额取 DB 真源：断言 provider 实际值，并挡住被作废的常量、已下线的总资产段与模型编造数字。
            assertThat(result.summary()).contains(expected, "中低风险", "DEMO")
                    .doesNotContain("999999", "R3", "328650.00", "总资产");
            assertThat(runs).hasSize(3); // two top-level runs plus the real wealth child
        }
    }

    @Test void noToolResponseIsExplicitAndDoesNotFallBackToDeterministicRouting() throws Exception {
        Model model = mock(Model.class);
        when(model.invoke(org.mockito.ArgumentMatchers.<List<BaseMessage>>any(), any()))
                .thenReturn(completedFuture(AssistantMessage.builder().content("余额查询成功").build()));
        List<com.fasterxml.jackson.databind.JsonNode> runs = new ArrayList<>();
        try (var pipeline = pipeline("no-tool.db", runs)) {
            var host = new WorkflowAgentHost(pipeline, compiler(), () -> model);
            assertThatThrownBy(() -> host.execute("查余额", request())).hasMessage("MODEL_NO_WORKFLOW_CALL");
            assertThat(runs).isEmpty();
        }
    }

    @Test void financialOrUnregisteredToolIsRejectedBeforeAnyWorkflowExecution() throws Exception {
        Model model = mock(Model.class);
        when(model.invoke(org.mockito.ArgumentMatchers.<List<BaseMessage>>any(), any()))
                .thenReturn(completedFuture(calls("execute_transfer", "run_balance_workflow")));
        List<com.fasterxml.jackson.databind.JsonNode> runs = new ArrayList<>();
        try (var pipeline = pipeline("forbidden.db", runs)) {
            var host = new WorkflowAgentHost(pipeline, compiler(), () -> model);
            assertThatThrownBy(() -> host.execute("转账", request())).hasMessage("READ_ONLY_TOOL_NOT_REGISTERED");
            assertThat(runs).isEmpty();
        }
    }

    @Test void providerFailureDoesNotRunAKeywordFallback() throws Exception {
        Model model = mock(Model.class);
        when(model.invoke(org.mockito.ArgumentMatchers.<List<BaseMessage>>any(), any()))
                .thenThrow(new IllegalStateException("provider unavailable"));
        List<com.fasterxml.jackson.databind.JsonNode> runs = new ArrayList<>();
        try (var pipeline = pipeline("provider.db", runs)) {
            var host = new WorkflowAgentHost(pipeline, compiler(), () -> model);
            assertThatThrownBy(() -> host.execute("查询余额", request())).hasMessage("MODEL_UNAVAILABLE").hasNoCause();
            assertThat(runs).isEmpty();
        }
    }

    @Test void malformedToolNameRejectsTheWholeBatchBeforeExecutingAnyValidSibling() throws Exception {
        Model model = mock(Model.class);
        when(model.invoke(org.mockito.ArgumentMatchers.<List<BaseMessage>>any(), any()))
                .thenReturn(completedFuture(AssistantMessage.builder().content("").toolCalls(List.of(
                        ToolCall.builder().id("missing-name").arguments("{}").index(0).build(),
                        ToolCall.builder().id("valid-sibling").name("run_balance_workflow").arguments("{}").index(1).build())).build()),
                        completedFuture(AssistantMessage.builder().content("done").build()));
        List<com.fasterxml.jackson.databind.JsonNode> runs = new ArrayList<>();
        try (var pipeline = pipeline("malformed.db", runs)) {
            assertThatThrownBy(() -> new WorkflowAgentHost(pipeline, compiler(), () -> model).execute("余额", request()))
                    .hasMessage("READ_ONLY_TOOL_NOT_REGISTERED");
            assertThat(runs).isEmpty();
        }
    }

    @Test void injectedToolIdentityFieldsAreRejectedBeforeAnyWorkflowExecution() throws Exception {
        Model model = mock(Model.class);
        when(model.invoke(org.mockito.ArgumentMatchers.<List<BaseMessage>>any(), any()))
                .thenReturn(completedFuture(AssistantMessage.builder().content("").toolCalls(List.of(ToolCall.builder().id("injected")
                        .name("run_balance_workflow").arguments("{\"systemKey\":\"forged\",\"turnId\":\"forged\"}").index(0).build())).build()));
        List<com.fasterxml.jackson.databind.JsonNode> runs = new ArrayList<>();
        try (var pipeline = pipeline("injected.db", runs)) {
            assertThatThrownBy(() -> new WorkflowAgentHost(pipeline, compiler(), () -> model).execute("余额", request()))
                    .hasMessage("WORKFLOW_TOOL_ARGUMENTS_INVALID");
            assertThat(runs).isEmpty();
        }
    }

    @Test void structuredRefusalRemainsDistinctFromProviderFailure() throws Exception {
        Model model = mock(Model.class);
        when(model.invoke(org.mockito.ArgumentMatchers.<List<BaseMessage>>any(), any()))
                .thenReturn(completedFuture(AssistantMessage.builder().content("").finishReason("content_filter").build()));
        List<com.fasterxml.jackson.databind.JsonNode> runs = new ArrayList<>();
        try (var pipeline = pipeline("refusal.db", runs)) {
            assertThatThrownBy(() -> new WorkflowAgentHost(pipeline, compiler(), () -> model).execute("只读请求", request()))
                    .hasMessage("MODEL_REFUSED");
            assertThat(runs).isEmpty();
        }
    }

    private WorkflowBankPipeline pipeline(String name, List<com.fasterxml.jackson.databind.JsonNode> runs) {
        return new WorkflowBankPipeline(temp.resolve(name), new GraphPublisher((path, body) -> {
            if (path.endsWith("graph-runs")) runs.add(new com.fasterxml.jackson.databind.ObjectMapper().readTree(body));
            return GraphReplies.reply(path, body, 200);
        }, "bank", "owner"), WorkflowBankSessions::newSession);
    }
    private static WorkflowPlanCompiler compiler() {
        return new WorkflowPlanCompiler(BankWorkflowTools::resolve, BankWorkflowPlans::require);
    }
    private static WorkflowRequestContext request() { return new WorkflowRequestContext("bank", "owner", "model-session", "server-input-turn", Context.root()); }
}
