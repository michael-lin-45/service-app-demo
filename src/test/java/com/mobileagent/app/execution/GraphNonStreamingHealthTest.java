package com.mobileagent.app.execution;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.mobileagent.app.data.*;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.observability.*;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.alibaba.cloud.ai.graph.StateGraph.*;

class GraphNonStreamingHealthTest {
    @ParameterizedTest @ValueSource(booleans={false,true})
    void actualGraphFirstAndCheckpointResumeKeepTheirResult(boolean resume) throws Exception {
        var bodies=new AtomicInteger();var turn=new TurnContext.Frozen("healthy-real-"+resume,"en-US",null);
        KeyStrategyFactory keys=() -> {
            Map<String,KeyStrategy> values=new HashMap<>();
            for(String key:List.of("messages","_latestUserInput","_threadId","_sessionId","_question","_outputContent","_isFinal","_outputType","_summaryContent","turn.id","turn.locale","turn.productCode"))values.put(key,new ReplaceStrategy());
            return values;
        };
        var graph=new StateGraph(keys).addNode("finish",CancellableNode.node_async(state -> {
            bodies.incrementAndGet();return Map.of("_outputContent","controlled result","_summaryContent","controlled summary","_isFinal",true);
        })).addEdge(START,"finish").addEdge("finish",END)
                .compile(CompileConfig.builder().saverConfig(SaverConfig.builder().register(new MemorySaver()).build())
                        .interruptBefore(resume?new String[]{"finish"}:new String[0]).build());
        var registry=new SubGraphRegistry(new SubGraphProperties());registry.bindGraph("CONTROL",graph,false);
        var engine=new GraphExecutionEngine(registry,mock(ObservabilityMetrics.class),mock(MetricsRegistry.class));
        String threadId="real-health-"+resume;TurnContext.open("real-health",turn);
        try {
            var input=new HashMap<String,Object>();input.put("_latestUserInput","controlled");
            if(resume) {
                graph.invoke(input,RunnableConfig.builder().threadId(threadId).addMetadata(CancellableNode.TURN_METADATA,turn).build());
                assertThat(bodies).hasValue(0);
            }
            var chunks=(resume?engine.resumeGraph(graph,"CONTROL","controlled answer",threadId):engine.executeGraph(graph,"CONTROL",input,threadId))
                    .collectList().block(Duration.ofSeconds(5));
            assertThat(chunks).hasSize(1);assertThat(chunks.get(0).getType()).isEqualTo(ChunkType.COMPLETE);
            assertThat(chunks.get(0).getContent()).isEqualTo("controlled result");assertThat(chunks.get(0).getSummary()).isEqualTo("controlled summary");
            assertThat(bodies).hasValue(1);assertThat(turn.cancellation().isCancelled()).isFalse();
        } finally {TurnContext.close("real-health",turn.turnId());TurnContext.bindCurrent(null);AgentSpanContext.clear();}
    }
}
