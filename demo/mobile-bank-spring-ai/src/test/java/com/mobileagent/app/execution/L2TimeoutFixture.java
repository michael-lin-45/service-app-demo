package com.mobileagent.app.execution;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.orchestration.StepResultSinkRegistry;
import com.mobileagent.app.orchestration.model.*;
import com.mobileagent.app.orchestration.tool.*;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static com.alibaba.cloud.ai.graph.StateGraph.*;

/** Fault source and independent counters only; real agent/tool/bridge/guards decide termination. */
public final class L2TimeoutFixture {
    public final AtomicInteger outerDisposals = new AtomicInteger();
    public final AtomicInteger models = new AtomicInteger(), bodies = new AtomicInteger(), subscriptions = new AtomicInteger(), disposals = new AtomicInteger();
    public final GraphExecutionEngine engine = mock(GraphExecutionEngine.class);
    public final List<StreamChunk> bridged = new java.util.concurrent.CopyOnWriteArrayList<>();
    public enum SourceMode { HEALTHY, NEVER, TICKING, ERROR_SIGNAL, ERROR_CHUNK }
    public final java.util.concurrent.atomic.AtomicBoolean markedBeforeDispose = new java.util.concurrent.atomic.AtomicBoolean();
    private final CompiledGraph graph;
    public L2TimeoutFixture(boolean healthy) throws Exception { this(healthy ? SourceMode.HEALTHY : SourceMode.NEVER); }
    public L2TimeoutFixture(SourceMode mode) throws Exception {
        var l2 = mock(CompiledGraph.class);
        var accessor = mock(OrchestrationStateAccessor.class);
        when(accessor.extractTraceId(any())).thenReturn("timeout-fixture");
        when(accessor.readSessionId(any())).thenReturn(Optional.of("timeout-fixture"));
        var props = new OrchestrationProperties();props.getGlobal().setTimeoutSeconds(1);
        Flux<StreamChunk> source = switch(mode) {
            case HEALTHY -> Flux.just(StreamChunk.complete("WEALTH_RECOMMEND", "controlled result"));
            case NEVER -> Flux.never();
            case TICKING -> Flux.interval(java.time.Duration.ofMillis(50)).map(ignored -> StreamChunk.chunk("WEALTH_RECOMMEND","controlled delta"));
            case ERROR_SIGNAL -> Flux.error(new IllegalStateException("RAW_PROVIDER_CANARY"));
            case ERROR_CHUNK -> Flux.just(StreamChunk.error("RAW_PROVIDER_CANARY"));
        };
        var sourceTurn = new java.util.concurrent.atomic.AtomicReference<TurnContext.Frozen>();
        source = source.doOnSubscribe(ignored -> { subscriptions.incrementAndGet();sourceTurn.set(TurnContext.boundExecution()); })
                .doOnCancel(() -> {
                    disposals.incrementAndGet();
                    var frozen=sourceTurn.get();
                    markedBeforeDispose.set(frozen!=null && frozen.cancellation().reason()==CancellationToken.Reason.TIMEOUT);
                });
        when(engine.executeGraph(eq(l2),anyString(),anyMap(),anyString())).thenReturn(source);
        when(engine.cancelGraph(eq(l2),anyString(),anyString(),anyString())).thenReturn(Flux.just(StreamChunk.complete("WEALTH_RECOMMEND","cancel acknowledged")));
        var sinks = mock(StepResultSinkRegistry.class);
        Sinks.Many<StreamChunk> sink = Sinks.many().multicast().onBackpressureBuffer();sink.asFlux().subscribe(bridged::add);
        when(sinks.getSink(anyString())).thenReturn(sink);
        var tool = new L2GraphTool(l2,engine,accessor,"wealth_recommend","controlled",sinks,props,mock(StepTypeResolver.class));
        var model=mock(ChatModel.class);
        var iterations=new java.util.concurrent.ConcurrentHashMap<String,AtomicInteger>();
        when(model.call(any(Prompt.class))).thenAnswer(ignored -> {
            models.incrementAndGet();
            String turnId=TurnContext.boundExecution().turnId();
            int call=iterations.computeIfAbsent(turnId,ignoredKey -> new AtomicInteger()).incrementAndGet();
            AssistantMessage message=call==1 ? AssistantMessage.builder().content("").toolCalls(List.of(
                    new AssistantMessage.ToolCall("timeout-tool","function","wealth_recommend","{\"input\":\"controlled\"}"))).build()
                    : new AssistantMessage("controlled completion");
            return new ChatResponse(List.of(new Generation(message)));
        });
        var agent=ReactAgent.builder().name("agent").model(model).tools(tool)
                .interceptors(AgentCancellationInterceptors.model(),AgentCancellationInterceptors.tool()).outputKey("answer").build();
        graph=new StateGraph(() -> new HashMap<>(Map.of("messages",new ReplaceStrategy(),"answer",new ReplaceStrategy())))
                .addNode("agent",agent.asNode(true,false))
                .addNode("next",CancellableNode.node_async(state -> { bodies.incrementAndGet();return Map.of(); }))
                .addEdge(START,"agent").addEdge("agent","next").addEdge("next",END).compile();
    }
    public void invoke(TurnContext.Frozen turn) {
        graph.invoke(Map.of("messages",List.of(new UserMessage("controlled"))),RunnableConfig.builder()
                .threadId(turn.turnId()).addMetadata(CancellableNode.TURN_METADATA,turn).addMetadata("_stream_",false).build());
    }
}
