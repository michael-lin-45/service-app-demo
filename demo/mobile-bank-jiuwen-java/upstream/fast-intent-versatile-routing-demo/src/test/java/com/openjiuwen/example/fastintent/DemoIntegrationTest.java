/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.output_parsers.BaseOutputParser;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.example.fastintent.matcher.HttpVersatileIntentWorkflowClient;
import com.openjiuwen.example.fastintent.runtime.DemoL2Runtimes;
import com.openjiuwen.example.fastintent.runtime.MockWorkflowServer;
import com.openjiuwen.example.handoff.mock.FastIntentMockWorkflows;
import com.openjiuwen.harness.tools.TodoStatus;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Parent Runtime -> A2A HTTP -> L2 Runtime -> real Adapter -> shared Mock SSE.
 */
class DemoIntegrationTest {
    private static MockWorkflowServer mock;
    private static DemoL2Runtimes l2;

    private final List<DemoAssembly> assemblies = new ArrayList<>();

    @BeforeAll
    static void start() throws Exception {
        Runner.start();
        mock = new MockWorkflowServer();
        l2 = new DemoL2Runtimes(mock);
    }

    @AfterAll
    static void stop() {
        if (l2 != null) {
            l2.close();
        }
        if (mock != null) {
            mock.close();
        }
        Runner.stop();
    }

    @AfterEach
    void closeAgents() {
        assemblies.forEach(DemoAssembly::close);
    }

    DemoAssembly assembly(boolean enabled) {
        DemoAssembly demo = new DemoAssembly(enabled, new HttpVersatileIntentWorkflowClient(
                mock.url("agent_fast_intent"), Duration.ofSeconds(2), Duration.ofSeconds(5), null), l2.endpoints());
        assemblies.add(demo);
        return demo;
    }

    DemoAssembly assembly(Model model, String workspace) {
        DemoAssembly demo = new DemoAssembly(true,
                new HttpVersatileIntentWorkflowClient(mock.url("agent_fast_intent"), Duration.ofSeconds(2),
                        Duration.ofSeconds(5), null),
                l2.endpoints(), "意图返回", Map.of("BALANCE", "a2a:balance-agent:balance", "TRANSFER",
                        "a2a:transfer-agent:transfer", "HOTEL", "a2a:hotel-agent:hotel"),
                12, 2000, model, 12, 600D, workspace);
        assemblies.add(demo);
        return demo;
    }

    static ServeRequest request(String session, String query) {
        ServeRequest request = new ServeRequest();
        request.setConversationId(session);
        request.setStream(false);
        request.setMessages(List.of(Map.of("role", "user", "content", query)));
        request.setMetadata(new LinkedHashMap<>(Map.of("runtime.parentTaskId", "parent-" + session)));
        return request;
    }

    static String query(DemoAssembly demo, String session, String input) {
        return String.valueOf(demo.orchestrator.query(request(session, input)).getResult());
    }

    @Test
    void directA2aCallReachesL2Adapter() throws Exception {
        DemoAssembly demo = assembly(true);
        var result = demo.remote.callOutcome(
                new com.openjiuwen.service.app.controller.a2a.client.RemoteCall("balance-agent", "查余额",
                        UUID.randomUUID().toString(), null, Map.of()),
                new com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller.EventObserver() {
                    /**
                     * Ignores status events while this test inspects the final remote outcome.
                     *
                     * @param event downstream event ignored by this outcome-focused observer
                     */
                    public void onStatus(org.a2aproject.sdk.spec.TaskStatusUpdateEvent event) {
                    }

                    /**
                     * Ignores artifact events while this test inspects the final remote outcome.
                     *
                     * @param event downstream event ignored by this outcome-focused observer
                     */
                    public void onArtifact(org.a2aproject.sdk.spec.TaskArtifactUpdateEvent event) {
                    }
                }).get(20, TimeUnit.SECONDS);
        assertThat(result.remoteState()).as(result.toString())
                .isEqualTo(org.a2aproject.sdk.spec.TaskState.TASK_STATE_INPUT_REQUIRED);
        assertThat(result.inputPrompt()).contains(FastIntentMockWorkflows.BALANCE_PROMPT);
    }

    @Test
    void balanceWaitsForCardAndCompletesWithoutModel() {
        DemoAssembly demo = assembly(true);
        String session = UUID.randomUUID().toString();
        assertThat(query(demo, session, "查余额")).contains(FastIntentMockWorkflows.BALANCE_PROMPT, "input_required");
        assertThat(query(demo, session, "第一个")).contains("1234", "100元").doesNotContain("input_required");
        assertThat(demo.modelCalls()).isZero();
        assertThat(demo.recognizer.calls()).isEqualTo(1);
        assertThat(demo.remote.calls()).hasSize(2);
    }

    @Test
    void transferWaitsForAccountThenAmount() {
        DemoAssembly demo = assembly(true);
        String session = UUID.randomUUID().toString();
        assertThat(query(demo, session, "我要转账")).contains("请输入转账收款账号", "input_required").doesNotContain("或改问余额");
        assertThat(query(demo, session, "0000")).contains("请问您要转账多少元？", "input_required");
        assertThat(query(demo, session, "一百元")).contains("0000", "一百元", "不执行交易").doesNotContain("input_required");
        assertThat(demo.recognizer.calls()).isEqualTo(1);
        assertThat(demo.modelCalls()).isZero();
        assertThat(demo.remote.calls()).hasSize(3);
    }

    @Test
    void invalidAccountDoesNotAdvanceToAmount() {
        DemoAssembly demo = assembly(true);
        String session = UUID.randomUUID().toString();
        query(demo, session, "我要转账");
        assertThat(query(demo, session, "12345")).contains("慢意图路径").doesNotContain("请问您要转账多少元",
                "versatile_handoff_not_in_scope");
        assertThat(demo.recognizer.calls()).isEqualTo(2);
        assertThat(demo.modelCalls()).isEqualTo(1);
    }

    @Test
    void invalidAmountReclassifiesInsteadOfCompletingTransfer() {
        DemoAssembly demo = assembly(true);
        String session = UUID.randomUUID().toString();
        query(demo, session, "我要转账");
        query(demo, session, "1234");
        assertThat(query(demo, session, "不知道")).contains("慢意图路径").doesNotContain("不执行交易",
                "versatile_handoff_not_in_scope");
        assertThat(demo.recognizer.calls()).isEqualTo(2);
        assertThat(demo.modelCalls()).isEqualTo(1);
    }

    @Test
    void transferAccountStageCanSwitchToHotel() {
        DemoAssembly demo = assembly(true);
        String session = UUID.randomUUID().toString();
        query(demo, session, "我要转账");
        assertThat(query(demo, session, "我要定酒店")).contains("酒店预订请求已收到")
                .doesNotContain("versatile_handoff_not_in_scope");
        assertThat(demo.remote.calls()).extracting(call -> call.agentName()).containsExactly("transfer-agent",
                "transfer-agent", "hotel-agent");
        assertThat(demo.remote.calls().get(1).message()).isEqualTo("我要定酒店");
        assertThat(demo.remote.calls().get(2).message()).isEqualTo("我要定酒店");
        assertThat(demo.recognizer.calls()).isEqualTo(2);
        assertThat(demo.modelCalls()).isZero();
    }

    @Test
    void transferAmountStageCanSwitchToBalanceThenResumeCardChoice() {
        DemoAssembly demo = assembly(true);
        String session = UUID.randomUUID().toString();
        query(demo, session, "我要转账");
        query(demo, session, "1234");
        assertThat(query(demo, session, "改查余额")).contains(FastIntentMockWorkflows.BALANCE_PROMPT, "input_required");
        assertThat(query(demo, session, "第二个")).contains("5678", "200元");
        assertThat(demo.recognizer.calls()).isEqualTo(2);
        assertThat(demo.modelCalls()).isZero();
        assertThat(demo.remote.calls()).hasSize(5);
    }

    @Test
    void balanceChoiceCanSwitchToTransferThenCompleteTwoStages() {
        DemoAssembly demo = assembly(true);
        String session = UUID.randomUUID().toString();
        query(demo, session, "查余额");
        assertThat(query(demo, session, "不查余额了，先转账吧")).contains("请输入转账收款账号")
                .doesNotContain("FAST_INTENT_REPEATED_TARGET");
        assertThat(query(demo, session, "5678")).contains("请问您要转账多少元？");
        assertThat(query(demo, session, "100.50元")).contains("5678", "100.50元", "不执行交易");
        assertThat(demo.recognizer.calls()).isEqualTo(2);
        assertThat(demo.modelCalls()).isZero();
    }

    @Test
    void transferCanSwitchToBalanceWithNegatedOldIntent() {
        DemoAssembly demo = assembly(true);
        String session = UUID.randomUUID().toString();
        query(demo, session, "我要转账");
        assertThat(query(demo, session, "不转账了，查余额")).contains(FastIntentMockWorkflows.BALANCE_PROMPT)
                .doesNotContain("FAST_INTENT_REPEATED_TARGET");
        assertThat(query(demo, session, "第一个")).contains("1234", "100元");
        assertThat(demo.recognizer.calls()).isEqualTo(2);
        assertThat(demo.modelCalls()).isZero();
    }

    @Test
    void ambiguousCardChoiceReturnsControlAndEntersSlowPath() {
        DemoAssembly demo = assembly(true);
        String session = UUID.randomUUID().toString();
        query(demo, session, "查余额");
        assertThat(query(demo, session, "1234或者5678")).contains("慢意图路径").doesNotContain("100元", "200元",
                "versatile_handoff_not_in_scope");
        assertThat(demo.recognizer.calls()).isEqualTo(2);
    }

    @Test
    void multiTaskSwitchAndDisabledKeepSlowPath() {
        DemoAssembly demo = assembly(true);
        String session = UUID.randomUUID().toString();
        query(demo, session, "查余额");
        assertThat(query(demo, session, "同时转账并订酒店")).contains("慢意图路径");
        assertThat(demo.modelCalls()).isEqualTo(1);
        DemoAssembly disabled = assembly(false);
        assertThat(query(disabled, UUID.randomUUID().toString(), "查余额")).contains("慢意图路径");
        assertThat(disabled.recognizer.calls()).isZero();
        assertThat(disabled.remote.calls()).isEmpty();
    }

    @Test
    void sequentialMultiTaskSwitchesFromFastToSlowPath() {
        DemoAssembly demo = assembly(true);
        for (String input : List.of("我想先查一查余额有多少钱，然后再转账", "先查余额，再转账", "查完余额后转账", "查余额并且订酒店")) {
            String session = UUID.randomUUID().toString();
            query(demo, session, "查余额");
            assertThat(query(demo, session, input)).contains("慢意图路径").doesNotContain("FAST_INTENT_REPEATED_TARGET",
                    "versatile_handoff_not_in_scope");
        }
        assertThat(demo.recognizer.calls()).isEqualTo(8);
        assertThat(demo.modelCalls()).isEqualTo(4);
    }

    @Test
    void plannedFallbackSurvivesBalanceAndTransferInterruptions() {
        PlanningSlowModel model = new PlanningSlowModel();
        String workspace = "target/planning-test-workspaces/" + UUID.randomUUID();
        DemoAssembly demo = assembly(model, workspace);
        String session = UUID.randomUUID().toString();

        assertThat(demo.agent.getConfig().isEnableTaskPlanning()).isTrue();
        assertThat(demo.agent.getConfig().isEnableTaskLoop()).isTrue();
        assertThat(demo.taskPlanningRail.registeredToolNames()).containsExactly("todo_create", "todo_list", "todo_get",
                "todo_modify");

        assertThat(query(demo, session, "查余额")).contains(FastIntentMockWorkflows.BALANCE_PROMPT);
        assertThat(query(demo, session, "我想先查一查余额有多少钱，然后再转账")).contains(FastIntentMockWorkflows.BALANCE_PROMPT,
                "input_required");
        assertThat(demo.loadTodos(session)).extracting(todo -> todo.getId(), todo -> todo.getStatus())
                .containsExactly(tuple("balance", TodoStatus.IN_PROGRESS), tuple("transfer", TodoStatus.PENDING));

        assertThat(query(demo, session, "第二个")).contains("第 1/2 步已完成", "尾号为5678", "200元", "接下来：请输入转账收款账号",
                "input_required");
        assertThat(demo.loadTodos(session)).extracting(todo -> todo.getId(), todo -> todo.getStatus())
                .containsExactly(tuple("balance", TodoStatus.COMPLETED), tuple("transfer", TodoStatus.IN_PROGRESS));

        assertThat(query(demo, session, "4321")).contains("请问您要转账多少元？", "input_required");
        assertThat(demo.loadTodos(session)).extracting(todo -> todo.getId(), todo -> todo.getStatus())
                .containsExactly(tuple("balance", TodoStatus.COMPLETED), tuple("transfer", TodoStatus.IN_PROGRESS));

        assertThat(query(demo, session, "100元")).contains("余额和转账均已完成");
        assertThat(demo.loadTodos(session))
                .allSatisfy(todo -> assertThat(todo.getStatus()).isEqualTo(TodoStatus.COMPLETED));
        assertThat(model.emittedTools()).containsExactly("todo_create", "intent_match", "todo_modify", "intent_match",
                "todo_modify");
        assertThat(model.emittedSemantics()).containsExactly("查余额后再转账", "余额已经查完，现在转账");
        assertThat(model.visibleTools()).allSatisfy(tools -> {
            assertThat(tools).contains("intent_match", "todo_create", "todo_modify");
            assertThat(tools).doesNotContain("a2a_delegate");
        });
        assertThat(demo.remote.calls()).extracting(call -> call.agentName()).containsExactly("balance-agent",
                "balance-agent", "balance-agent", "balance-agent", "transfer-agent", "transfer-agent",
                "transfer-agent");
        assertThat(demo.remote.calls().get(2).message()).isEqualTo("查余额");
        assertThat(demo.remote.calls().get(4).message()).isEqualTo("转账");
    }

    @Test
    void firstRequestMultiTaskUsesScopedSemanticsAcrossAllInterruptions() {
        PlanningSlowModel model = new PlanningSlowModel();
        DemoAssembly demo = assembly(model, "target/direct-planning-test-workspaces/" + UUID.randomUUID());
        String session = UUID.randomUUID().toString();

        assertThat(query(demo, session, "我想先查一查余额有多少钱，然后再转账")).contains(FastIntentMockWorkflows.BALANCE_PROMPT,
                "input_required");
        assertThat(query(demo, session, "第二个")).contains("请输入转账收款账号", "input_required")
                .doesNotContain(FastIntentMockWorkflows.BALANCE_PROMPT);
        assertThat(query(demo, session, "2468")).contains("请问您要转账多少元？", "input_required")
                .doesNotContain(FastIntentMockWorkflows.BALANCE_PROMPT);
        assertThat(query(demo, session, "100元")).contains("余额和转账均已完成");

        assertThat(model.emittedSemantics()).containsExactly("查余额后再转账", "余额已经查完，现在转账");
        assertThat(demo.remote.calls()).extracting(call -> call.agentName()).containsExactly("balance-agent",
                "balance-agent", "transfer-agent", "transfer-agent", "transfer-agent");
        assertThat(demo.remote.calls()).extracting(call -> call.message()).containsExactly("查余额", "第二个", "转账", "2468",
                "100元");
        assertThat(demo.loadTodos(session))
                .allSatisfy(todo -> assertThat(todo.getStatus()).isEqualTo(TodoStatus.COMPLETED));
    }

    @Test
    void fastToPlannedFallbackShowsCompletedStepOnceBeforeNextInterrupt() {
        DemoAssembly demo = assembly(new PlanningSlowModel("查询成功：尾号为1234的卡余额为100元（模拟）"),
                "target/plan-result-test-workspaces/" + UUID.randomUUID());
        String session = UUID.randomUUID().toString();

        assertThat(query(demo, session, "我要转账")).contains("请输入转账收款账号");
        assertThat(query(demo, session, "先查余额，然后再转账")).contains(FastIntentMockWorkflows.BALANCE_PROMPT);
        assertThat(query(demo, session, "第一个")).contains("第 1/2 步已完成", "尾号为1234", "100元", "接下来：请输入转账收款账号");
        assertThat(query(demo, session, "2468")).contains("请问您要转账多少元？").doesNotContain("第 1/2 步已完成", "100元");
    }

    @Test
    void slowModelCanStillUseLegacyIntentMatch() {
        DemoAssembly demo = assembly(true);
        assertThat(query(demo, UUID.randomUUID().toString(), "同时通过慢路匹配订酒店")).contains("酒店预订请求已收到");
        assertThat(demo.modelCalls()).isEqualTo(2);
        assertThat(demo.recognizer.calls()).isEqualTo(1);
    }

    @Test
    void concurrentSessionsDoNotShareCardOrTransferStage() throws Exception {
        DemoAssembly demo = assembly(true);
        ExecutorService pool = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(8),
                new ThreadPoolExecutor.CallerRunsPolicy());
        try {
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                final int index = i;
                results.add(pool.submit(() -> {
                    String session = UUID.randomUUID().toString();
                    if (index % 2 == 0) {
                        query(demo, session, "查余额");
                        return query(demo, session, index == 0 ? "1234" : "5678");
                    }
                    query(demo, session, "我要转账");
                    query(demo, session, index == 1 ? "1111" : "3333");
                    return query(demo, session, "50元");
                }));
            }
            assertThat(results.get(0).get(25, TimeUnit.SECONDS)).contains("1234", "100元");
            assertThat(results.get(1).get(25, TimeUnit.SECONDS)).contains("1111", "50元");
            assertThat(results.get(2).get(25, TimeUnit.SECONDS)).contains("5678", "200元");
            assertThat(results.get(3).get(25, TimeUnit.SECONDS)).contains("3333", "50元");
            assertThat(demo.recognizer.calls()).isEqualTo(4);
            assertThat(demo.modelCalls()).isZero();
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void streamingTransferHasBothInputStagesAndFinalAnswer() throws Exception {
        DemoAssembly demo = assembly(true);
        String session = UUID.randomUUID().toString();
        assertThat(stream(demo, session, "我要转账")).contains("请输入转账收款账号", "interrupt");
        assertThat(stream(demo, session, "1234")).contains("请问您要转账多少元？", "interrupt");
        assertThat(stream(demo, session, "100元")).contains("1234", "100元", "不执行交易");
        assertThat(demo.modelCalls()).isZero();
        assertThat(demo.recognizer.calls()).isEqualTo(1);
    }

    @Test
    void streamingBalanceSwitchesToHotelThroughControlSignal() throws Exception {
        DemoAssembly demo = assembly(true);
        String session = UUID.randomUUID().toString();
        assertThat(stream(demo, session, "查余额")).contains(FastIntentMockWorkflows.BALANCE_PROMPT, "interrupt");
        assertThat(stream(demo, session, "我要订酒店")).contains("酒店预订请求已收到").doesNotContain("fast-intent:",
                "versatile_handoff_not_in_scope");
        assertThat(demo.modelCalls()).isZero();
        assertThat(demo.recognizer.calls()).isEqualTo(2);
    }

    @Test
    void streamingPlannedFallbackShowsCompletedStepBeforeNextInterrupt() throws Exception {
        DemoAssembly demo = assembly(new PlanningSlowModel(),
                "target/stream-plan-result-test-workspaces/" + UUID.randomUUID());
        String session = UUID.randomUUID().toString();

        assertThat(stream(demo, session, "我要转账")).contains("请输入转账收款账号");
        assertThat(stream(demo, session, "先查余额，然后再转账")).contains(FastIntentMockWorkflows.BALANCE_PROMPT);
        assertThat(stream(demo, session, "第二个")).contains("第 1/2 步已完成", "尾号为5678", "200元", "接下来：请输入转账收款账号");
        assertThat(stream(demo, session, "2468")).contains("请问您要转账多少元？").doesNotContain("第 1/2 步已完成", "200元");
    }

    private static String stream(DemoAssembly demo, String session, String query) throws Exception {
        List<QueryChunk> chunks = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();
        ServeRequest request = request(session, query);
        request.setStream(true);
        demo.orchestrator.streamQuery(request, new QueryStreamObserver() {
            /**
             * Processes the next query output chunk.
             *
             * @param chunk next query output chunk
             */
            public void onNext(QueryChunk chunk) {
                chunks.add(chunk);
            }

            /**
             * Handles a query stream failure.
             *
             * @param error failure reported by the query stream
             */
            public void onError(Throwable error) {
                errors.add(error);
            }

            /**
             * Receives stream completion; no additional output is required.
             */
            public void onComplete() {
            }

            public boolean isCancelled() {
                return false;
            }
        });
        assertThat(errors).isEmpty();
        return new ObjectMapper().writeValueAsString(chunks);
    }

    private static final class PlanningSlowModel extends Model {
        private static final ObjectMapper JSON = new ObjectMapper();

        private final AtomicInteger phase = new AtomicInteger();
        private final List<String> emittedTools = new ArrayList<>();
        private final List<String> emittedSemantics = new ArrayList<>();
        private final List<List<String>> visibleTools = new ArrayList<>();
        private final String balanceResult;

        private PlanningSlowModel() {
            this("查询成功：尾号为5678的卡余额为200元（模拟）");
        }

        private PlanningSlowModel(String balanceResult) {
            super(ModelClientConfig.builder().clientProvider("OpenAI").apiKey("test-unused")
                    .apiBase("http://127.0.0.1:1").build(), ModelRequestConfig.builder().modelName("test").build());
            this.balanceResult = balanceResult;
        }

        List<String> emittedTools() {
            return emittedTools;
        }

        List<String> emittedSemantics() {
            return emittedSemantics;
        }

        List<List<String>> visibleTools() {
            return visibleTools;
        }

        @Override
        public AssistantMessage invoke(Object messages, Object tools, Float temperature, Float topP, String model,
                Integer maxTokens, String stop, BaseOutputParser parser, Float timeout, Map<String, Object> kwargs) {
            visibleTools.add(toolNames(tools));
            return switch (phase.getAndIncrement()) {
                case 0 -> tool("todo_create",
                        Map.of("tasks",
                                List.of(Map.of("id", "balance", "content", "查余额", "activeForm", "正在查询余额", "description",
                                        "选择银行卡并查询余额"),
                                        Map.of("id", "transfer", "content", "转账", "activeForm", "正在办理转账", "description",
                                                "补充账号和金额并办理转账"))));
                case 1 -> tool("intent_match", Map.of("semantic", "查余额后再转账"));
                case 2 -> tool("todo_modify",
                        Map.of("action", "update", "todos",
                                List.of(Map.of("id", "balance", "status", "completed", "result_summary", balanceResult),
                                        Map.of("id", "transfer", "status", "in_progress"))));
                case 3 -> tool("intent_match", Map.of("semantic", "余额已经查完，现在转账"));
                case 4 -> tool("todo_modify", Map.of("action", "update", "todos",
                        List.of(Map.of("id", "transfer", "status", "completed", "result_summary", "已接收转账信息"))));
                default ->
                    AssistantMessage.builder().role("assistant").content("余额和转账均已完成（模拟）。").finishReason("stop").build();
            };
        }

        @Override
        public Iterator<AssistantMessageChunk> stream(Object messages, Object tools, Float temperature, Float topP,
                String model, Integer maxTokens, String stop, BaseOutputParser parser, Float timeout,
                Map<String, Object> kwargs) {
            AssistantMessage result = invoke(messages, tools, temperature, topP, model, maxTokens, stop, parser,
                    timeout, kwargs);
            return List
                    .of(AssistantMessageChunk.builder().role("assistant").content(result.getContent())
                            .toolCalls(result.getToolCalls()).finishReason(result.getFinishReason()).build())
                    .iterator();
        }

        private AssistantMessage tool(String name, Map<String, Object> arguments) {
            emittedTools.add(name);
            if ("intent_match".equals(name) && arguments.get("semantic") instanceof String semantic) {
                emittedSemantics.add(semantic);
            }
            try {
                return AssistantMessage.builder().role("assistant").content("")
                        .toolCalls(List.of(ToolCall.builder().id("plan:" + phase.get()).name(name)
                                .arguments(JSON.writeValueAsString(arguments)).type("function").build()))
                        .finishReason("tool_calls").build();
            } catch (java.io.IOException exception) {
                throw new IllegalStateException(exception);
            }
        }

        private static List<String> toolNames(Object tools) {
            if (!(tools instanceof List<?> list)) {
                return List.of();
            }
            return list.stream().filter(ToolInfo.class::isInstance).map(ToolInfo.class::cast).map(ToolInfo::getName)
                    .toList();
        }
    }
}
