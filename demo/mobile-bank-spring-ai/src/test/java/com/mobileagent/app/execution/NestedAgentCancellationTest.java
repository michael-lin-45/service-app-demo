package com.mobileagent.app.execution;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.mobileagent.app.i18n.TurnContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import reactor.core.publisher.Flux;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import static com.alibaba.cloud.ai.graph.StateGraph.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class NestedAgentCancellationTest {
    @AfterEach void clear() { TurnContext.bindCurrent(null); Thread.interrupted(); }

    @Test void cancelledMetadataPreventsRawModelWithoutAnyObservabilityContext() throws Exception {
        var turn = turn(); turn.cancellation().cancel();
        var models = new AtomicInteger(); var tools = new AtomicInteger();
        var model = model(() -> { models.incrementAndGet(); return finalAnswer(); });
        var graph = graph(agent(model, tool(() -> { tools.incrementAndGet(); return "done"; }), false));
        cancelled(() -> graph.invoke(input(), config(turn, false)));
        assertThat(models).hasValue(0); assertThat(tools).hasValue(0);
        assertThat(TurnContext.boundExecution()).isNull();
    }

    @Test void cancelledToolCannotContinueToSecondToolOrNextModelEvenIfItClearsInterrupt() throws Exception {
        toolCancellation(false);
    }

    @Test void parallelToolsRecoverRequestMetadataOnTheirExecutorThreads() throws Exception {
        // One permit makes pending tool bodies observable; already-entered side effects are not rolled back.
        toolCancellation(true);
    }

    private void toolCancellation(boolean parallel) throws Exception {
        var turn = turn(); var models = new AtomicInteger(); var tools = new AtomicInteger();
        var model = model(() -> models.incrementAndGet() == 1 ? calls(2) : finalAnswer());
        var graph = graph(agent(model, tool(() -> {
            assertThat(TurnContext.boundExecution()).isSameAs(turn);
            tools.incrementAndGet(); turn.cancellation().cancel();
            Thread.currentThread().interrupt(); Thread.interrupted(); // fault: third-party code consumes interruption
            return "already executed";
        }), parallel));
        cancelled(() -> graph.invoke(input(), config(turn, false)));
        assertThat(tools).hasValue(1); assertThat(models).hasValue(1);
        assertThat(TurnContext.boundExecution()).isNull();
    }

    @Test void healthyNestedModelToolModelCycleStillCompletes() throws Exception {
        var turn = turn(); var models = new AtomicInteger(); var tools = new AtomicInteger();
        var graph = graph(agent(model(() -> models.incrementAndGet() == 1 ? calls(1) : finalAnswer()),
                tool(() -> { tools.incrementAndGet(); return "done"; }), false));
        var result = graph.invoke(input(), config(turn, false));
        assertThat(result).isPresent(); assertThat(models).hasValue(2); assertThat(tools).hasValue(1);
        assertThat(result.orElseThrow().data().values()).noneMatch(TurnContext.Frozen.class::isInstance);
        assertThat(TurnContext.boundExecution()).isNull();
    }

    @Test void sharedAgentKeepsTwoConcurrentRequestsIsolated() throws Exception {
        var first = turn(); var second = turn(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var model = model(() -> {
            if (TurnContext.boundExecution() == first) {
                entered.countDown();
                try { assertThat(release.await(5, TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException error) { throw new CompletionException(error); }
            }
            return finalAnswer();
        });
        var graph = graph(agent(model, tool(() -> "unused"), false));
        var executor = Executors.newFixedThreadPool(2);
        try {
            var cancelled = executor.submit(() -> catchThrowable(() -> graph.invoke(input(), config(first, false))));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue(); first.cancellation().cancel();
            assertThat(executor.submit(() -> graph.invoke(input(), config(second, false))).get(5, TimeUnit.SECONDS)).isPresent();
            release.countDown(); assertThat(isCancellation(cancelled.get(5, TimeUnit.SECONDS))).isTrue();
            assertThat(second.cancellation().isCancelled()).isFalse();
        } finally { release.countDown(); executor.shutdownNow(); }
    }

    @Test void coldModelStreamCannotSubscribeAfterCancellation() {
        var turn = turn(); var subscriptions = new AtomicInteger();
        var request = ModelRequest.builder().messages(List.of(new UserMessage("controlled")))
                .context(Map.of(CancellableNode.TURN_METADATA, turn)).build();
        var response = AgentCancellationInterceptors.model().interceptModel(request, ignored -> ModelResponse.of(
                Flux.defer(() -> { subscriptions.incrementAndGet(); return Flux.just(finalAnswer()); })));
        turn.cancellation().cancel();
        cancelled(() -> ((Flux<?>) response.getMessage()).blockLast(Duration.ofSeconds(5)));
        assertThat(subscriptions).hasValue(0);
    }

    @Test void cancellationDuringActualNestedStreamDoesNotExecuteReturnedTools() throws Exception {
        var turn = turn(); var models = new AtomicInteger(); var tools = new AtomicInteger();
        var model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(ignored -> Flux.defer(() -> {
            models.incrementAndGet(); turn.cancellation().cancel(); return Flux.just(calls(1));
        }));
        var graph = graph(agent(model, tool(() -> { tools.incrementAndGet(); return "done"; }), false));
        cancelled(() -> graph.stream(input(), config(turn, true)).blockLast(Duration.ofSeconds(5)));
        assertThat(models).hasValue(1); assertThat(tools).hasValue(0);
    }

    @Test void actualChatClientStreamBindsTheTurnAtModelEntryAndColdSourceSubscription() throws Exception {
        var turn = turn(); var entries = new AtomicInteger(); var subscriptions = new AtomicInteger();
        var model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(ignored -> {
            entries.incrementAndGet();
            assertThat(TurnContext.boundExecution()).as("actual model.stream entry").isSameAs(turn);
            return Flux.defer(() -> {
                subscriptions.incrementAndGet();
                assertThat(TurnContext.boundExecution()).as("cold provider subscription").isSameAs(turn);
                return Flux.just(finalAnswer());
            });
        });
        assertThat(TurnContext.boundExecution()).isNull();
        var graph = graph(agent(model, tool(() -> "unused"), false));
        assertThat(graph.stream(input(), config(turn, true)).collectList().block(Duration.ofSeconds(5))).isNotEmpty();
        assertThat(entries).hasValue(1); assertThat(subscriptions).hasValue(1);
        assertThat(TurnContext.boundExecution()).isNull();
    }

    @Test void ordinaryProviderFailureKeepsFrameworkErrorMessageContract() throws Exception {
        var model = model(() -> { throw new IllegalStateException("controlled unavailable"); });
        var agent = agent(model, tool(() -> "unused"), false);
        assertThat(agent.call("controlled", config(turn(), false)).getText()).contains("controlled unavailable");
    }

    @Test void explicitUserLanguageLeavesChineseAndMachineContractsUnchanged() {
        var en = turn();
        var zh = new TurnContext.Frozen("zh-user", "zh-CN", null);
        for (var current : List.of(en, zh)) {
            var original = ModelRequest.builder().messages(List.of(new UserMessage("controlled")))
                    .systemMessage(new org.springframework.ai.chat.messages.SystemMessage("controlled system"))
                    .context(Map.of(CancellableNode.TURN_METADATA, current)).tools(List.of("probe")).build();
            AgentCancellationInterceptors.model(com.mobileagent.app.i18n.PromptRole.USER_VISIBLE)
                    .interceptModel(original, received -> {
                        if (current == en) {
                            assertThat(received.getSystemMessage().getText()).contains(com.mobileagent.app.i18n.PromptAssembler.RESPONSE_LANGUAGE);
                        } else assertThat(received).isSameAs(original);
                        assertThat(received.getMessages()).isEqualTo(original.getMessages());
                        assertThat(received.getTools()).isEqualTo(original.getTools());
                        assertThat(received.getContext()).isEqualTo(original.getContext());
                        return ModelResponse.of(new AssistantMessage("controlled"));
                    });
            assertThat(original.getSystemMessage().getText()).isEqualTo("controlled system");
            AgentCancellationInterceptors.model().interceptModel(original, received -> {
                assertThat(received).isSameAs(original);
                return ModelResponse.of(new AssistantMessage("controlled"));
            });
        }
    }

    private static ReactAgent agent(ChatModel model, ToolCallback tool, boolean parallel) {
        return ReactAgent.builder().name("inner").model(model).tools(tool)
                .interceptors(AgentCancellationInterceptors.model(), AgentCancellationInterceptors.tool())
                .parallelToolExecution(parallel).maxParallelTools(1).outputKey("result").build();
    }
    private static CompiledGraph graph(ReactAgent agent) throws Exception {
        return new StateGraph(() -> new HashMap<>(Map.of("messages", new ReplaceStrategy(), "result", new ReplaceStrategy())))
                .addNode("inner", agent.asNode(true, false)).addEdge(START, "inner").addEdge("inner", END).compile();
    }
    private static RunnableConfig config(TurnContext.Frozen turn, boolean stream) {
        return RunnableConfig.builder().threadId(turn.turnId()).addMetadata(CancellableNode.TURN_METADATA, turn)
                .addMetadata("_stream_", stream).build();
    }
    private static Map<String, Object> input() { return Map.of("messages", List.of(new UserMessage("controlled"))); }
    private static TurnContext.Frozen turn() { return new TurnContext.Frozen(UUID.randomUUID().toString(), "en-US", null); }
    private static ChatModel model(Supplier<ChatResponse> call) {
        var model = mock(ChatModel.class); when(model.call(any(Prompt.class))).thenAnswer(ignored -> call.get()); return model;
    }
    private static ToolCallback tool(Supplier<String> call) {
        return new ToolCallback() {
            public ToolDefinition getToolDefinition() { return DefaultToolDefinition.builder().name("probe").description("controlled").inputSchema("{\"type\":\"object\",\"properties\":{}}").build(); }
            public String call(String input) { return call.get(); }
        };
    }
    private static ChatResponse finalAnswer() { return new ChatResponse(List.of(new Generation(new AssistantMessage("controlled completion")))); }
    private static ChatResponse calls(int count) {
        var calls = new ArrayList<AssistantMessage.ToolCall>();
        for (int i = 0; i < count; i++) calls.add(new AssistantMessage.ToolCall("tool-" + i, "function", "probe", "{}"));
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").toolCalls(calls).build())));
    }
    private static boolean isCancellation(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) if (cause instanceof CancellationException) return true;
        return false;
    }
    private static void cancelled(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThat(catchThrowable(call)).isNotNull().satisfies(error -> assertThat(isCancellation(error)).isTrue());
    }
}
