package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.banking.BankingPort;
import com.mobileagent.app.execution.CancellableNode;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WealthRecommendCancellationTest {
    @Test void absentRecommendationIsAnErrorInsteadOfACompletionPlaceholder() {
        var configuration = new WealthRecommendGraphConfig(null, null, null, null, null, null, null, null);
        assertThatThrownBy(() -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                configuration, "formatOutputNode", new com.alibaba.cloud.ai.graph.OverAllState(Map.of())))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test void actualTurnStateReachesRecommendationModelAndForwardsItsRealResult() throws Exception {
        var turn = new TurnContext.Frozen("healthy-recommend", "en-US", null);
        var calls = new AtomicInteger();
        var extract = mock(ChatModel.class);
        when(extract.call(any(Prompt.class))).thenReturn(response(new AssistantMessage("{\"riskLevel\":\"稳健\",\"investGoal\":\"短期\"}")));
        var model = mock(ChatModel.class);
        var answer = response(new AssistantMessage("Steady Gain Balanced, Code WLB-WJ: controlled recommendation."));
        java.util.function.Function<Prompt, ChatResponse> provider = prompt -> {
            assertThat(prompt.getSystemMessage().getText()).contains(com.mobileagent.app.i18n.PromptAssembler.RESPONSE_LANGUAGE);
            calls.incrementAndGet();
            if (prompt.getInstructions().stream().noneMatch(message -> message instanceof org.springframework.ai.chat.messages.ToolResponseMessage))
                return response(AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall(
                        "actual-query", "function", "query_products", "{\"riskLevel\":\"稳健\",\"productType\":\"理财\"}"))).build());
            return answer;
        };
        when(model.call(any(Prompt.class))).thenAnswer(call -> provider.apply(call.getArgument(0)));
        when(model.stream(any(Prompt.class))).thenAnswer(call -> reactor.core.publisher.Flux.just(provider.apply(call.getArgument(0))));
        var revoice = mock(ChatModel.class);
        var copied = new java.util.concurrent.atomic.AtomicReference<String>();
        when(revoice.stream(any(Prompt.class))).thenAnswer(call -> {
            Prompt prompt = call.getArgument(0);
            copied.set(prompt.getUserMessage().getText());
            return reactor.core.publisher.Flux.just(answer);
        });
        var configuration = new WealthRecommendGraphConfig(extract, MemorySaver::new, new com.mobileagent.app.mock.MockBankingService(), model,
                ChatClient.create(revoice), new ObjectMapper(), mock(SubGraphRegistry.class), mock(MemorySessionStateStoreAdapter.class));
        var graph = configuration.wealthRecommendGraph();
        var config = RunnableConfig.builder().threadId("healthy-recommend").addMetadata(CancellableNode.TURN_METADATA, turn).build();
        try {
            graph.graphResponseStream(Map.of("messages", List.of(new UserMessage("recommend products")),
                    "_latestUserInput", "recommend products", "_sessionId", "healthy-recommend",
                    "turn.locale", "en-US", "turn.id", turn.turnId()), config)
                    .collectList().block(java.time.Duration.ofSeconds(10));
            assertThat(calls).as("actual recommendation body plus actual query response reached the model").hasValue(2);
            assertThat(copied.get()).isEqualTo(answer.getResult().getOutput().getText());
        } finally { TurnContext.bindCurrent(null); }
    }

    @Test void cancelledNestedRecommendationCannotExecuteItsReturnedToolCall() throws Exception {
        var turn = new TurnContext.Frozen("nested-recommend", "en-US", null);
        var modelCalls = new AtomicInteger();
        var extract = mock(ChatModel.class);
        when(extract.call(any(Prompt.class))).thenReturn(response(new AssistantMessage("{\"riskLevel\":\"稳健\",\"investGoal\":\"中期\"}")));
        var model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            if (modelCalls.incrementAndGet() == 1) {
                turn.cancellation().cancel(); // fault: disconnect while provider is running
                return response(AssistantMessage.builder().content("").toolCalls(List.of(
                        new AssistantMessage.ToolCall("query-1", "function", "query_products", "{\"riskLevel\":\"稳健\"}"))).build());
            }
            return response(new AssistantMessage("controlled completion"));
        });
        var banking = mock(BankingPort.class);
        var configuration = new WealthRecommendGraphConfig(extract, MemorySaver::new, banking, model,
                ChatClient.create(model), new ObjectMapper(), mock(SubGraphRegistry.class), mock(MemorySessionStateStoreAdapter.class));
        var graph = configuration.wealthRecommendGraph();
        var config = RunnableConfig.builder().threadId("nested-recommend")
                .addMetadata(CancellableNode.TURN_METADATA, turn).addMetadata("_stream_", false).build();
        try {
            var failure = catchThrowable(() -> graph.invoke(Map.of("messages", List.of(new UserMessage("recommend products")),
                    "_latestUserInput", "recommend products", "_sessionId", "nested-recommend"), config));
            assertThat(modelCalls.get()).as("actual nested model reached").isGreaterThanOrEqualTo(1);
            verify(banking, never()).wealthFilter(any(), any(), any(), any(String.class));
            assertThat(modelCalls).hasValue(1);
            assertThat(failure).isNotNull().satisfies(error -> assertThat(hasCancellation(error)).isTrue());
        } finally { TurnContext.bindCurrent(null); Thread.interrupted(); }
    }

    @Test void productionSummaryModelReceivesEnglishConstraintWithoutTelemetry() throws Exception {
        var turn = new TurnContext.Frozen("english-summary", "en-US", null);
        var prompts = new java.util.ArrayList<Prompt>();
        var model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            prompts.add(call.getArgument(0)); return response(new AssistantMessage("controlled summary"));
        });
        var agent = new com.mobileagent.app.orchestration.OrchAgentConfig().summaryAgent(model);
        var config = RunnableConfig.builder().threadId(turn.turnId())
                .addMetadata(CancellableNode.TURN_METADATA, turn).addMetadata("_stream_", false).build();
        try {
            agent.call("summarize internal riskLevel=稳健", config);
            assertThat(prompts).hasSize(1);
            assertThat(prompts.get(0).getSystemMessage().getText()).contains(com.mobileagent.app.i18n.PromptAssembler.RESPONSE_LANGUAGE);
        } finally { TurnContext.bindCurrent(null); }
    }

    @Test void productionSummaryAgentCannotStartModelForCancelledMetadata() throws Exception {
        var turn = new TurnContext.Frozen("nested-summary", "en-US", null);
        turn.cancellation().cancel();
        var calls = new AtomicInteger();
        var model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            calls.incrementAndGet(); return response(new AssistantMessage("controlled summary"));
        });
        var agent = new com.mobileagent.app.orchestration.OrchAgentConfig().summaryAgent(model);
        var config = RunnableConfig.builder().threadId("nested-summary")
                .addMetadata(CancellableNode.TURN_METADATA, turn).addMetadata("_stream_", false).build();
        try {
            assertThatThrownBy(() -> agent.call("summarize", config))
                    .satisfies(error -> assertThat(hasCancellation(error)).isTrue());
            assertThat(calls).hasValue(0);
        } finally { TurnContext.bindCurrent(null); Thread.interrupted(); }
    }

    private static boolean hasCancellation(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause())
            if (cause instanceof java.util.concurrent.CancellationException) return true;
        return false;
    }
    private static ChatResponse response(AssistantMessage message) { return new ChatResponse(List.of(new Generation(message))); }

    @Test void actualEnglishRecommendationPreparationUsesEnglishFramework() {
        var captured=new java.util.ArrayList<Prompt>();var model=mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(c->{captured.add(c.getArgument(0));return reactor.core.publisher.Flux.just(response(new AssistantMessage("controlled answer")));});
        var graph=new WealthRecommendGraphConfig(null,null,null,null,ChatClient.create(model),null,null,null);
        var turn=new TurnContext.Frozen("recommend-instructions","en-US",null);TurnContext.bindCurrent(turn);
        try {
            var state=new com.alibaba.cloud.ai.graph.OverAllState(Map.of("turn.locale","en-US","wealthRecommend_riskLevel","稳健","wealthRecommend_investGoal","短期","_latestUserInput","Recommend new-energy products","recommend_result",new AssistantMessage("controlled original recommendation")));
            @SuppressWarnings("unchecked") var prepared=(Map<String,Object>)org.springframework.test.util.ReflectionTestUtils.invokeMethod(graph,"prepareRecommendInputNode",state);
            var messages=(List<?>)prepared.get("messages");
            org.assertj.core.api.SoftAssertions.assertSoftly(check -> {
                check.assertThat(((UserMessage)messages.get(0)).getText())
                        .startsWith("Provide personalized investment recommendations")
                        .contains("Risk preference: Balanced","Investment horizon: Short-term","query_products","new-energy")
                        .doesNotContain("稳健","短期");
            });
        } finally {TurnContext.bindCurrent(null);}
    }
}
