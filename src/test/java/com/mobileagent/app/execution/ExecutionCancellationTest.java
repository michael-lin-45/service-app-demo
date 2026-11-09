package com.mobileagent.app.execution;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.observability.ObsChatModel;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import static com.alibaba.cloud.ai.graph.StateGraph.*;
import static com.mobileagent.app.execution.CancellableNode.node_async;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class ExecutionCancellationTest {
    @AfterEach void clean() { Thread.interrupted(); TurnContext.close("same-session", "first"); TurnContext.close("same-session", "second"); }

    @Test void interruptionCauseIsPreservedButSocketTimeoutIsNotCancellation() {
        CancellationGuard.rethrowIfCancelled(new RuntimeException(new SocketTimeoutException("timeout")));
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
        assertThatThrownBy(() -> CancellationGuard.rethrowIfCancelled(new RuntimeException(new InterruptedException())))
                .isInstanceOf(CancellationException.class);
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    @Test void cancelledRequestCannotStartAModelEvenAfterRegistryCleanupAndInterruptWasCleared() {
        var frozen = new TurnContext.Frozen("first", "en-US", null);
        TurnContext.open("same-session", frozen);
        frozen.cancellation().cancel();
        TurnContext.close("same-session", "first");
        // A running node keeps its own runtime reference after request registry removal.
        TurnContext.bindCurrent(frozen);
        ChatModel provider = mock(ChatModel.class);
        var meters = new SimpleMeterRegistry();
        try {
            var model = new ObsChatModel(provider, meters, "fixture", "L2", "ParameterExtraction");
            assertThatThrownBy(() -> model.call(new Prompt("hello"))).isInstanceOf(CancellationException.class);
            verifyNoInteractions(provider);
            assertThat(meters.getMeters()).isEmpty();
        } finally { meters.close(); }
    }

    @Test void cancellationIsIsolatedFromTheNextTurnInTheSameSession() {
        var first = new TurnContext.Frozen("first", "en-US", null);
        var second = new TurnContext.Frozen("second", "zh-CN", null);
        first.cancellation().cancel();
        TurnContext.open("same-session", second);
        CancellationGuard.check();
        assertThat(second.cancellation().isCancelled()).isFalse();
    }

    @Test void coldModelStreamCannotStartAfterItsCapturedTurnWasCancelledOnAnotherThread() {
        var frozen = new TurnContext.Frozen("first", "en-US", null);
        var entries = new AtomicInteger();
        var provider = mock(ChatModel.class);
        when(provider.stream(any(Prompt.class))).thenReturn(reactor.core.publisher.Flux.defer(() -> {
            entries.incrementAndGet();
            return reactor.core.publisher.Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("late output")))));
        }));
        var meters = new SimpleMeterRegistry();
        try {
            TurnContext.open("same-session", frozen);
            var cold = new ObsChatModel(provider, meters, "fixture", "L2", "ParameterExtraction").stream(new Prompt("hello"));
            TurnContext.close("same-session", "first");
            frozen.cancellation().cancel();
            assertThatThrownBy(() -> cold.blockLast(Duration.ofSeconds(5))).isInstanceOf(CancellationException.class);
            assertThat(entries).hasValue(0);
        } finally { meters.close(); }
    }

    @Test void compiledGraphCannotRunNextBodyAfterProviderIgnoresInterruptionAndReturns() throws Exception {
        var frozen = new TurnContext.Frozen("first", "en-US", null);
        AtomicInteger first = new AtomicInteger(); AtomicInteger next = new AtomicInteger();
        var graph = new StateGraph(() -> Map.of("value", new ReplaceStrategy()))
                .addNode("model", node_async(state -> {
                    first.incrementAndGet(); frozen.cancellation().cancel();
                    Thread.interrupted(); // fault injection: a provider swallowed the interrupt
                    return Map.of("value", 1);
                }))
                .addNode("purchase", node_async(state -> { next.incrementAndGet(); return Map.of("value", 2); }))
                .addEdge(START, "model").addEdge("model", "purchase").addEdge("purchase", END)
                .compile(CompileConfig.builder().build());
        var config = RunnableConfig.builder().threadId("cancel-graph").addMetadata(CancellableNode.TURN_METADATA, frozen).build();
        assertThatThrownBy(() -> graph.stream(Map.of("value", 0), config).blockLast(Duration.ofSeconds(5)))
                .satisfies(error -> assertThat(causeChain(error)).anyMatch(CancellationException.class::isInstance));
        assertThat(first).hasValue(1); assertThat(next).hasValue(0);
        assertThat(TurnContext.current()).isNull();
    }

    @Test void cancelledBeforeGraphEntryDoesNotInvokeTheBodyAndBusinessCancelIsIndependent() throws Exception {
        var frozen = new TurnContext.Frozen("first", "zh-CN", null); frozen.cancellation().cancel();
        var calls = new AtomicInteger();
        var action = node_async(state -> { calls.incrementAndGet(); return Map.of(); });
        var state = new com.alibaba.cloud.ai.graph.OverAllState(Map.of("_cancelSignal", true));
        var cancelled = RunnableConfig.builder().addMetadata(CancellableNode.TURN_METADATA, frozen).build();
        assertThatThrownBy(() -> action.apply(state, cancelled).join()).satisfies(error ->
                assertThat(causeChain(error)).anyMatch(CancellationException.class::isInstance));
        assertThat(calls).hasValue(0);
        var healthy = new TurnContext.Frozen("second", "zh-CN", null);
        action.apply(state, RunnableConfig.builder().addMetadata(CancellableNode.TURN_METADATA, healthy).build()).join();
        assertThat(calls).hasValue(1);
        assertThat(healthy.cancellation().isCancelled()).isFalse();
    }

    private static List<Throwable> causeChain(Throwable error) {
        List<Throwable> result = new ArrayList<>();
        while (error != null && !result.contains(error)) { result.add(error); error = error.getCause(); }
        return result;
    }
}
