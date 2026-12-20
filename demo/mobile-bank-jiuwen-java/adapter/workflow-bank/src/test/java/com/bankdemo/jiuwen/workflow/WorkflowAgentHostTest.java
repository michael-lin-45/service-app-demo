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

    @Test void openAiApiBaseAddsVersionExactlyOnce() {
        assertThat(WorkflowAgentHost.normalizeApiBase("https://token.sensenova.cn"))
                .isEqualTo("https://token.sensenova.cn/v1");
        assertThat(WorkflowAgentHost.normalizeApiBase("https://gateway.example/compatible-mode/"))
                .isEqualTo("https://gateway.example/compatible-mode/v1");
        assertThat(WorkflowAgentHost.normalizeApiBase("https://token.sensenova.cn/v1/"))
                .isEqualTo("https://token.sensenova.cn/v1");
        assertThat(WorkflowAgentHost.normalizeApiBase("https://token.sensenova.cn/v1"))
                .isEqualTo("https://token.sensenova.cn/v1");
        assertThat(WorkflowAgentHost.normalizeApiBase("")).isEmpty();
    }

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
            assertThat(result.summary()).contains(expected, "共享理财产品来源当前不可用", "WAITING_SOURCE",
                    "SHARED_PRODUCT_SOURCE_NOT_CONFIGURED")
                    .doesNotContain("999999", "R3", "328650.00", "总资产", "暂无符合条件的产品");
            assertThat(runs).hasSize(3); // two top-level runs plus the real wealth child
        }
    }

    @Test void selectedWealthFiltersReachTheSharedSpringCatalogThroughTheRealWorkflow() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var requestBody = new java.util.concurrent.atomic.AtomicReference<String>();
        server.createContext("/internal/bank/wealth-recommendations", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            byte[] response = """
                    {"status":"COMPLETED","source":"SpringProductCatalog","catalogVersion":"spring-catalog-v4",
                     "recommendations":[{"code":"WLB-WJ","name":"稳利宝稳健版","riskLevel":"R2",
                     "riskLabel":"中低风险","yieldText":"3.35%","term":"灵活申赎",
                     "minInvest":"1000.00 CNY","fee":"0.1%","assets":"债券"}]}
                    """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var body = exchange.getResponseBody()) { body.write(response); }
        });
        server.start();
        try {
            var client = SharedProductRecommendationClient.fromKnowledgeBinding("http://127.0.0.1:"
                    + server.getAddress().getPort() + "/internal/bank/product-knowledge",
                    "test-ingest-token-000000000000");
            var compiler = new WorkflowPlanCompiler(name -> BankWorkflowTools.resolve(name, client),
                    BankWorkflowPlans::require);
            Model model = mock(Model.class);
            var call = ToolCall.builder().id("wealth-call").name("run_wealth_workflow")
                    .arguments("{\"query\":\"model query\",\"risk\":\"激进\","
                            + "\"productType\":\"基金\",\"focusArea\":\"科技\"}").index(0).build();
            when(model.invoke(org.mockito.ArgumentMatchers.<List<BaseMessage>>any(), any()))
                    .thenReturn(completedFuture(AssistantMessage.builder().content("").toolCalls(List.of(call)).build()),
                            completedFuture(AssistantMessage.builder().content("done").build()));
            try (var pipeline = pipeline("wealth-filter.db", new ArrayList<>())) {
                var host = new WorkflowAgentHost(pipeline, compiler, () -> model);
                var filters = Map.of("query", "看看有什么理财产品", "risk", "稳健",
                        "productType", "理财", "focusArea", "全部");
                var result = host.execute("看看有什么理财产品\n用户补充筛选条件：理财", request(), filters);

                var actualRequest = new com.fasterxml.jackson.databind.ObjectMapper().readTree(requestBody.get());
                assertThat(actualRequest.path("query").asText()).isEqualTo("看看有什么理财产品");
                assertThat(actualRequest.path("risk").asText()).isEqualTo("稳健");
                assertThat(actualRequest.path("productType").asText()).isEqualTo("理财");
                assertThat(actualRequest.path("focusArea").asText()).isEqualTo("全部");
                assertThat(result.summary()).contains("WLB-WJ", "稳利宝稳健版");
            }
        } finally {
            server.stop(0);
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
