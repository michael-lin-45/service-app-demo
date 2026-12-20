package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.WorkflowOutput;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.execution.GraphExecutionEngine;
import com.mobileagent.app.orchestration.tool.L2GraphTool;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import java.util.ArrayList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class L2DisplayContentTest {
    @AfterEach void clear() { TurnContext.bindCurrent(null); }

    private WorkflowOutput bridge(Flux<StreamChunk> source, ArrayList<StreamChunk> emitted) throws Exception {
        TurnContext.bindCurrent(new TurnContext.Frozen("display-contract", "en-US", null));
        var tool = new L2GraphTool(mock(CompiledGraph.class), mock(GraphExecutionEngine.class),
                mock(com.mobileagent.app.orchestration.tool.OrchestrationStateAccessor.class),
                "wealth_recommend", "test", mock(StepResultSinkRegistry.class),
                new OrchestrationProperties(), mock(StepTypeResolver.class));
        Sinks.Many<StreamChunk> sink = Sinks.many().unicast().onBackpressureBuffer();
        sink.asFlux().subscribe(emitted::add);
        var method = L2GraphTool.class.getDeclaredMethod("bridgeFluxToSinkAndBlock", Flux.class, Sinks.Many.class, String.class, int.class);
        method.setAccessible(true);
        return (WorkflowOutput) method.invoke(tool, source, sink, "display-contract", 5);
    }

    @Test void successfulStreamingBodyReachesSummaryWithoutReemittingOrIncludingThink() throws Exception {
        var events = new ArrayList<StreamChunk>();
        var first = StreamChunk.chunk("WEALTH_RECOMMEND", "No dedicated new-energy product matches. ");
        var second = StreamChunk.chunk("WEALTH_RECOMMEND", "Here is a broader alternative: WLB-WJ.");
        var terminal = StreamChunk.complete("WEALTH_RECOMMEND", null, "WEALTH_RECOMMEND: riskLevel=稳健");
        var result = bridge(Flux.just(StreamChunk.think("WEALTH_RECOMMEND", "PRIVATE_REASONING"), first, second, terminal), events);
        assertThat(result.getContent()).isEqualTo(first.getContent() + second.getContent());
        assertThat(result.getSummary()).isEqualTo("WEALTH_RECOMMEND: riskLevel=稳健");
        assertThat(events.stream().filter(e -> e.getType() == com.mobileagent.app.data.ChunkType.CHUNK).toList())
                .containsExactly(first, second);
        assertThat(terminal.getContent()).isNull();
    }

    @Test void explicitTerminalBodyWinsWithoutConcatenatingAnEarlierDraft() throws Exception {
        var result = bridge(Flux.just(StreamChunk.chunk("WEALTH_RECOMMEND", "earlier draft"),
                StreamChunk.complete("WEALTH_RECOMMEND", "Actual final result")), new ArrayList<>());
        assertThat(result.getContent()).isEqualTo("Actual final result");
    }

    @Test void interruptedPartialBodyDoesNotBecomeCompletedResult() throws Exception {
        var terminal = StreamChunk.builder().type(com.mobileagent.app.data.ChunkType.INTERRUPTED)
                .intent("WEALTH_RECOMMEND").question("What is your risk preference?").build();
        var result = bridge(Flux.just(StreamChunk.chunk("WEALTH_RECOMMEND", "unfinished draft"), terminal), new ArrayList<>());
        assertThat(result.getContent()).isNull();
        assertThat(result.getQuestion()).isEqualTo("What is your risk preference?");
    }
}
