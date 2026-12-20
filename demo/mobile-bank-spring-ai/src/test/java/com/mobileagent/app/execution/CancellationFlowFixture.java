package com.mobileagent.app.execution;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.controller.BankController;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.domain.*;
import com.mobileagent.app.infrastructure.SseOutputAdapter;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.memory.model.DomainState;
import com.mobileagent.app.observability.*;
import com.mobileagent.app.router.domain.DomainRouter;
import com.mobileagent.app.router.registry.*;
import com.mobileagent.app.router.subgraph.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.retry.backoff.BackOffInterruptedException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static com.alibaba.cloud.ai.graph.StateGraph.*;
import static com.mobileagent.app.execution.CancellableNode.node_async;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import reactor.core.publisher.Flux;

/** External model/persistence fixtures only; routing, fallback, SSE and graph execution stay real. */
public final class CancellationFlowFixture implements AutoCloseable {
    public final CountDownLatch modelEntered = new CountDownLatch(1), modelInterrupted = new CountDownLatch(1), release = new CountDownLatch(1), turnCancelled = new CountDownLatch(1);
    public final AtomicInteger modelCalls = new AtomicInteger(), graphBodies = new AtomicInteger(), keywordRecoveries = new AtomicInteger();
    public final AtomicLong activeTurns = new AtomicLong();
    public final AtomicBoolean tokenMarkedBeforeInterrupt = new AtomicBoolean();
    public final AtomicReference<TurnContext.Frozen> firstTurn = new AtomicReference<>();
    public final BankController controller;
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    public CancellationFlowFixture() throws Exception {
        this(false);
    }

    public CancellationFlowFixture(boolean nestedModel) throws Exception {
        var store = mock(MemorySessionStateStoreAdapter.class);
        when(store.getDomainState(anyString(), anyString())).thenAnswer(call -> new DomainState("TRANSFER"));
        when(store.formatChatHistoryAsMessages(anyString(), anyInt(), anyString())).thenReturn(List.of());
        var metrics = mock(MetricsRegistry.class);
        doAnswer(call -> { activeTurns.set(call.getArgument(1, Double.class).longValue()); return null; })
                .when(metrics).setCatalogGauge(eq("RUN-017"), anyDouble());
        doAnswer(call -> { turnCancelled.countDown(); return null; })
                .when(metrics).recordCatalogDuration(eq("RUN-002"), anyLong(), eq("result"), eq("cancelled"));
        var observations = mock(ObservabilityMetrics.class);
        var registry = new SubGraphRegistry(new SubGraphProperties()) {
            @Override public String guessIntentFromInput(String input) { keywordRecoveries.incrementAndGet(); return super.guessIntentFromInput(input); }
        };
        registry.register("TRANSFER", "转账", "receiver,amount", true, "OPERATION", "转账");
        ChatModel provider = mock(ChatModel.class);
        when(provider.call(any(Prompt.class))).thenAnswer(call -> {
            firstTurn.compareAndSet(null, TurnContext.boundExecution());
            if (modelCalls.incrementAndGet() == 1 && !nestedModel) {
                firstTurn.set(TurnContext.boundExecution()); modelEntered.countDown();
                try { release.await(20, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) {
                    tokenMarkedBeforeInterrupt.set(firstTurn.get().cancellation().isCancelled());
                    modelInterrupted.countDown();
                    throw new BackOffInterruptedException("controlled model retry interrupted", interrupted);
                }
            }
            return new ChatResponse(List.of(new Generation(new AssistantMessage("{\"intent_name\":\"TRANSFER\",\"rewritten_input\":\"我要转账\"}"))));
        });
        var client = ChatClient.create(new ObsChatModel(provider, meters, "controlled-model", "L1-LLM2", "SubGraphRouter"));
        var strategies = (KeyStrategyFactory) () -> {
            Map<String, KeyStrategy> keys = new HashMap<>();
            for (String key : List.of("messages", "_latestUserInput", "_question", "_sessionId", "_threadId", "_outputContent", "turn.id", "turn.locale")) keys.put(key, new ReplaceStrategy());
            return keys;
        };
        var graphBuilder = new StateGraph(strategies)
                .addNode("execute", node_async(state -> { graphBodies.incrementAndGet(); return Map.of("_outputContent", "controlled completion"); }))
                .addEdge("execute", END);
        if (nestedModel) {
            ChatModel nestedProvider = mock(ChatModel.class);
            var firstNested = new AtomicBoolean(true);
            java.util.function.Supplier<ChatResponse> nestedCall = () -> {
                modelCalls.incrementAndGet();
                if (firstNested.compareAndSet(true, false)) {
                    modelEntered.countDown();
                    try { release.await(20, TimeUnit.SECONDS); }
                    catch (InterruptedException interrupted) {
                        tokenMarkedBeforeInterrupt.set(firstTurn.get().cancellation().isCancelled());
                        modelInterrupted.countDown();
                        throw new BackOffInterruptedException("controlled nested model interrupted", interrupted);
                    }
                }
                return new ChatResponse(List.of(new Generation(new AssistantMessage("controlled nested completion"))));
            };
            when(nestedProvider.call(any(Prompt.class))).thenAnswer(call -> nestedCall.get());
            when(nestedProvider.stream(any(Prompt.class))).thenAnswer(call -> Flux.defer(() -> Flux.just(nestedCall.get())));
            var agent = ReactAgent.builder().name("nested")
                    .model(new ObsChatModel(nestedProvider, meters, "controlled-nested", "L2-LLM", "NestedFixture"))
                    .interceptors(AgentCancellationInterceptors.model(), AgentCancellationInterceptors.tool()).build();
            graphBuilder.addNode("nested", agent.asNode(true, false)).addEdge(START, "nested").addEdge("nested", "execute");
        } else { graphBuilder.addEdge(START, "execute"); }
        var graph = graphBuilder.compile(CompileConfig.builder()
                .saverConfig(SaverConfig.builder().register(new MemorySaver()).build()).build());
        registry.bindGraph("TRANSFER", graph);
        var engine = new GraphExecutionEngine(registry, observations, metrics);
        var handler = new MultiSubAgentDomainService.Builder()
                .domainName("TRANSFER").domainKey("transfer").logTag("CancellationFixture")
                .contextRouter(new ContextRouter(client, registry, new ObjectMapper()))
                .intentResolver(new SubGraphResolver(new SubGraphRouter(client, registry, new ObjectMapper()), registry))
                .graphExecutionEngine(engine).subGraphRegistry(registry).globalSessionStore(store)
                .handledIntents(List.of(new AbstractDomainService.IntentInfo("TRANSFER", "转账")))
                .build();
        var domains = new DomainServiceRegistry(); domains.register("TRANSFER", handler);
        var l0 = mock(DomainRouter.class);
        when(l0.route(anyString(), anyString(), anySet())).thenReturn(new DomainRouter.DomainResult("TRANSFER", null, "DETERMINISTIC:keyword"));
        var bridge = mock(SessionBridge.class);
        when(bridge.freezeAcceptedTurn(any(), any(), any(), any())).thenCallRealMethod();
        controller = new BankController(l0, domains, store, new SseOutputAdapter(new ObjectMapper()), observations,
                bridge, metrics, new TurnLifecycleMetrics(metrics));
    }

    @Override public void close() { release.countDown(); meters.close(); }
}
