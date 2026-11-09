package com.mobileagent.app.execution;

import com.alibaba.cloud.ai.graph.*;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.observability.*;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import java.time.Duration;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class GraphStreamingFailureTest {
    @Test void failedFutureCannotBecomeCompleteAndItsPublicErrorFollowsFrozenLocale() {
        for (String locale : List.of("en-US", "zh-CN")) {
            var frozen = new TurnContext.Frozen("future-error-" + locale, locale, null);
            TurnContext.open("future-error", frozen);
            try {
                var graph = graph(new IllegalStateException("RAW_PROVIDER_CANARY"));
                var results = engine().executeGraph(graph, "WEALTH_RECOMMEND", new HashMap<>(), "future-error")
                        .collectList().block(Duration.ofSeconds(5));
                assertThat(results).hasSize(1);
                assertThat(results.get(0).getType()).isEqualTo(com.mobileagent.app.data.ChunkType.ERROR);
                assertThat(results.get(0).getErrorMessage()).contains(locale.equals("en-US") ? "Execution" : "执行")
                        .doesNotContain("RAW_PROVIDER_CANARY");
                verify(graph, never()).getState(any(RunnableConfig.class));
            } finally { TurnContext.close("future-error", frozen.turnId()); TurnContext.bindCurrent(null); }
        }
    }
    @Test void cancelledFutureStillPropagatesInsteadOfReturningUnavailableOrComplete() {
        assertThatThrownBy(() -> engine().executeGraph(graph(new java.util.concurrent.CancellationException("controlled")),
                "WEALTH_RECOMMEND", new HashMap<>(), "future-cancel").collectList().block(Duration.ofSeconds(5)))
                .isInstanceOf(java.util.concurrent.CancellationException.class);
    }
    private GraphExecutionEngine engine() {
        var registry = mock(SubGraphRegistry.class);
        when(registry.isStreamable(anyString())).thenReturn(true);
        return new GraphExecutionEngine(registry, mock(ObservabilityMetrics.class), mock(MetricsRegistry.class));
    }
    private CompiledGraph graph(Throwable failure) {
        var graph = mock(CompiledGraph.class);
        when(graph.graphResponseStream(anyMap(), any(RunnableConfig.class))).thenReturn(Flux.just(GraphResponse.<NodeOutput>error(failure)));
        return graph;
    }
}
