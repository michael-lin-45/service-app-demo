package com.mobileagent.app.execution;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.action.AsyncNodeAction;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.observability.*;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.UserMessage;
import reactor.core.publisher.Flux;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GraphBlockingDeadlineTest {

    @ParameterizedTest @ValueSource(booleans={false,true})
    void realGesFirstAndResumeCancelTheActualGraphSubscription(boolean resume) throws Exception {
        var turn=new TurnContext.Frozen("blocking-source-"+resume,"en-US",null);
        var cancelled=new CountDownLatch(1);var terminal=new CountDownLatch(1);
        var markedBeforeCancel=new AtomicBoolean();var error=new AtomicReference<Throwable>();
        var blockStarted=new CountDownLatch(1);
        var saver=new MemorySaver();
        var threadId="blocking-thread";
        var graph=blockingGraph(saver,resume,blockStarted);
        var registry=new SubGraphRegistry(new SubGraphProperties());
        var engine=new GraphExecutionEngine(registry,mock(ObservabilityMetrics.class),mock(MetricsRegistry.class));
        var input=new HashMap<String,Object>();
        input.put("messages",List.of(new UserMessage("controlled")));

        TurnContext.open("blocking-source",turn);
        if(resume){
            // Real checkpoint owned by this graph/saver: seed the interrupt before the blocking node.
            engine.executeGraph(graph,"CONTROL",input,threadId).blockLast();
        }
        Thread driver=new Thread(() -> {
            TurnContext.bindCurrent(turn);
            try {
                Flux<com.mobileagent.app.data.StreamChunk> source=resume
                        ? engine.resumeGraph(graph,"CONTROL","controlled",threadId)
                        : engine.executeGraph(graph,"CONTROL",input,threadId);
                source=source.doOnCancel(() -> {
                    markedBeforeCancel.set(turn.cancellation().reason()==CancellationToken.Reason.TIMEOUT);cancelled.countDown();
                });
                TurnDeadline.apply(source,turn,Duration.ofSeconds(4)).subscribe(ignored -> {},failure -> {error.set(failure);terminal.countDown();},terminal::countDown);
            } finally { TurnContext.bindCurrent(null); }
        },"owned-ges-deadline-driver");
        driver.setDaemon(true);driver.start();
        try {
            assertThat(blockStarted.await(6,TimeUnit.SECONDS)).as("actual internal Graph source entered").isTrue();
            assertThat(terminal.await(6,TimeUnit.SECONDS)).isTrue();
            assertThat(cancelled.await(3,TimeUnit.SECONDS)).as("actual internal Graph source cancelled before fixture cleanup").isTrue();
            assertThat(markedBeforeCancel).isTrue();assertThat(TurnAbortException.find(error.get())).isNotNull();
            driver.join(1000);assertThat(driver.isAlive()).isFalse();
        } finally {
            // Cleanup after assertions only: this must not supply the production cancellation oracle.
            if(driver.isAlive()) {driver.interrupt();driver.join(2000);}
            TurnContext.close("blocking-source",turn.turnId());TurnContext.bindCurrent(null);AgentSpanContext.clear();Thread.interrupted();
        }
    }

    private CompiledGraph blockingGraph(MemorySaver saver, boolean interruptBeforeBlock,
                                        CountDownLatch blockStarted) throws Exception {
        KeyStrategyFactory keys=() -> {
            Map<String,KeyStrategy> values=new HashMap<>();
            for(String key:List.of("messages","_latestUserInput","_threadId","_question","_prepared")){
                values.put(key,new ReplaceStrategy());
            }
            return values;
        };
        var graph=new StateGraph(keys)
                .addNode("block",(AsyncNodeAction) state -> {
                    blockStarted.countDown();
                    return new CompletableFuture<Map<String,Object>>();
                })
                .addEdge(START,"block")
                .addEdge("block",END);
        var compile=CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build());
        if(interruptBeforeBlock){
            compile.interruptBefore(new String[]{"block"});
        }
        return graph.compile(compile.build());
    }
}
