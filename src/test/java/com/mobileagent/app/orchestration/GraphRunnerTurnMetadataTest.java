package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.*;
import com.mobileagent.app.execution.CancellableNode;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.router.domain.DomainRouter;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import java.time.Duration;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GraphRunnerTurnMetadataTest {
    @Test void failedGraphResponseIsNotSilentlyConvertedToAnEmptyPlan() {
        var graph = mock(CompiledGraph.class);
        when(graph.graphResponseStream(anyMap(), any(RunnableConfig.class)))
                .thenReturn(Flux.just(GraphResponse.<NodeOutput>error(new IllegalStateException("controlled node failure"))));
        var scanner = mock(L1InterruptScanner.class);
        when(scanner.scan(anyString(), anyString())).thenReturn(new L1InterruptScanner.L1InterruptScanResult(null, List.of()));
        var runner = new GraphRunner(graph, new StepResultSinkRegistry(), mock(DomainRouter.class),
                mock(MemorySessionStateStoreAdapter.class), new OrchestrationProperties(), scanner);
        assertThatThrownBy(() -> runner.startOrchestration("graph-error-session", "controlled input")
                .collectList().block(Duration.ofSeconds(5)))
                .hasRootCauseInstanceOf(IllegalStateException.class);
    }

    @Test void startAndResumeCarryTheFrozenTurnIntoNestedAgents() throws Exception {
        var graph = mock(CompiledGraph.class);
        var frozen = new TurnContext.Frozen("metadata-en-turn", "en-US", null);
        var expected = new java.util.concurrent.atomic.AtomicReference<>(frozen);
        when(graph.graphResponseStream(anyMap(), any(RunnableConfig.class))).thenAnswer(call -> {
            RunnableConfig config = call.getArgument(1);
            assertThat(config.metadata(CancellableNode.TURN_METADATA)).contains(expected.get());
            return Flux.empty();
        });
        var scanner = mock(L1InterruptScanner.class);
        when(scanner.scan(anyString(), anyString())).thenReturn(new L1InterruptScanner.L1InterruptScanResult(null, List.of()));
        var runner = new GraphRunner(graph, new StepResultSinkRegistry(), mock(DomainRouter.class),
                mock(MemorySessionStateStoreAdapter.class), new OrchestrationProperties(), scanner);
        TurnContext.open("metadata-session", frozen);
        try {
            runner.startOrchestration("metadata-session", "original user input").collectList().block(Duration.ofSeconds(5));
            TurnContext.close("metadata-session", frozen.turnId());
            var resumed = new TurnContext.Frozen("metadata-zh-turn", "zh-CN", null);
            expected.set(resumed);
            TurnContext.open("metadata-session", resumed);
            runner.resumeGraph("metadata-session", "own-graph", "resume input", new HashMap<>()).collectList().block(Duration.ofSeconds(5));
            @SuppressWarnings("unchecked") var updates = org.mockito.ArgumentCaptor.forClass(Map.class);
            verify(graph).updateState(any(RunnableConfig.class), updates.capture(), isNull());
            assertThat(updates.getValue()).containsEntry(com.mobileagent.app.orchestration.model.OrchestrationStateKeys.TURN_ID, resumed.turnId())
                    .containsEntry(com.mobileagent.app.orchestration.model.OrchestrationStateKeys.TURN_LOCALE, "zh-CN");
        } finally {
            TurnContext.close("metadata-session", frozen.turnId());
            TurnContext.close("metadata-session", expected.get().turnId());
            TurnContext.bindCurrent(null);
        }
    }
}
