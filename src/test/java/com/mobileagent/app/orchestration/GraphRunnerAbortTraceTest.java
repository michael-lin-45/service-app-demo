package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.state.StateSnapshot;
import com.mobileagent.app.execution.*;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.observability.trace.GraphTraceLifecycleListener;
import com.mobileagent.app.orchestration.model.*;
import com.mobileagent.app.router.domain.DomainRouter;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Flux;
import java.time.Duration;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static com.alibaba.cloud.ai.graph.StateGraph.*;

class GraphRunnerAbortTraceTest {
    @ParameterizedTest
    @CsvSource({"timeout,FAILED", "user,CANCELLED", "user-error,CANCELLED", "error,FAILED", "waiting,WAITING_USER", "healthy,COMPLETED"})
    void finalizerPublishesActualOutcomeInsteadOfUnconditionalSuccess(String mode,String expected) throws Exception {
        var exporter=InMemorySpanExporter.create();
        try(var provider=SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var listener=new GraphTraceLifecycleListener(provider.get("abort-test"),"orchestration-abort");
            var real=new StateGraph(() -> new HashMap<>()).addNode("unused",CancellableNode.node_async(state -> Map.of()))
                    .addEdge(START,"unused").addEdge("unused",END)
                    .compile(CompileConfig.builder().withLifecycleListener(listener).build());
            var graph=spy(real);
            Map<String,Object> data=new HashMap<>();data.put(GraphLifecycleListener.EXECUTION_ID_KEY,"run-"+mode);
            data.put(OrchestrationStateKeys.ORCH_OUTPUT_CONTENT,"controlled completion");
            if(mode.equals("waiting"))data.put(OrchestrationStateKeys.WAITING_QUESTION,"controlled question");
            var state=new OverAllState(data);var snapshot=mock(StateSnapshot.class);when(snapshot.state()).thenReturn(state);
            doReturn(snapshot).when(graph).getState(any(RunnableConfig.class));
            doAnswer(call -> {
                listener.onStart("__START__",data,call.getArgument(1));
                if(mode.equals("timeout") || mode.equals("user"))return Flux.never();
                if(mode.equals("user-error")) { TurnContext.boundExecution().cancellation().cancel();return Flux.error(new java.util.concurrent.CancellationException("controlled cancellation")); }
                if(mode.equals("error"))return Flux.error(new IllegalStateException("controlled failure"));
                return Flux.empty();
            }).when(graph).graphResponseStream(anyMap(),any(RunnableConfig.class));
            var scanner=mock(L1InterruptScanner.class);
            when(scanner.scan(anyString(),anyString())).thenReturn(new L1InterruptScanner.L1InterruptScanResult(null,List.of()));
            var runner=new GraphRunner(graph,new StepResultSinkRegistry(),mock(DomainRouter.class),
                    mock(MemorySessionStateStoreAdapter.class),new OrchestrationProperties(),scanner);
            var turn=new TurnContext.Frozen("trace-turn-"+mode,"en-US",null);TurnContext.open("trace-session",turn);
            try {
                var source=runner.startOrchestration("trace-session","controlled");
                if(mode.equals("user")) {
                    var subscription=source.subscribe();turn.cancellation().cancel();subscription.dispose();
                } else if(mode.equals("timeout")) {
                    assertThatThrownBy(() -> TurnDeadline.apply(source,turn,Duration.ofMillis(100)).blockLast(Duration.ofSeconds(5)));
                } else if(mode.equals("error") || mode.equals("user-error")) assertThatThrownBy(() -> source.blockLast(Duration.ofSeconds(5)));
                else source.blockLast(Duration.ofSeconds(5));
                var run=exporter.getFinishedSpanItems().stream().filter(s -> s.getName().equals("agent.graph.run orchestration-abort")).findFirst().orElseThrow();
                assertThat(run.getAttributes().get(AttributeKey.stringKey("graph.outcome"))).isEqualTo(expected);
                assertThat(run.getStatus().getStatusCode()).isEqualTo(expected.equals("FAILED")?StatusCode.ERROR:StatusCode.UNSET);
            } finally { TurnContext.close("trace-session",turn.turnId());TurnContext.bindCurrent(null);AgentSpanContext.clear(); }
        } finally { exporter.close(); }
    }
}
