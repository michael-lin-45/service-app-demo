package com.bankdemo.jiuwen.result.meter;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class NativeModelMeterObservationTest {
    static final class Recording implements NativeExecutionMeter {
        final List<TrustedExecution.TrustedLlmCompletion> values=new CopyOnWriteArrayList<>();
        final List<TrustedExecution.TrustedLlmCall> calls=new CopyOnWriteArrayList<>();
        public LlmMeasurement beginLlm(TrustedExecution.TrustedLlmCall call){calls.add(call);return values::add;}
        public void toolExecuted(TrustedExecution.TrustedToolExecution ignored){throw new AssertionError("not a tool call");}
        public boolean exporting(){return true;}
    }
    private static final List<BaseMessage> INPUT = List.of(new UserMessage("input"));
    private static final ModelInvokeOptions OPTIONS = ModelInvokeOptions.builder().build();
    private static Model model() { return spy(new Model(mock(Model.ModelClient.class))); }
    private static AssistantMessage invoke(Model m) {return m.invoke(INPUT,OPTIONS).toCompletableFuture().join();}
    private static Iterator<AssistantMessageChunk> stream(Model m) {return m.stream(INPUT,OPTIONS);}
    @Test void syncPreservesAllArgumentsAndResultIdentity() {
        var original=model();var sink=new Recording();var now=new AtomicLong(10);
        var result=mock(AssistantMessage.class);
        var pending=new CompletableFuture<AssistantMessage>();
        doReturn(pending).when(original).invoke(INPUT, OPTIONS);
        var wrapped=new NativeModelMeterObservation(original,sink,now::get);
        var observed=wrapped.invoke(INPUT, OPTIONS);
        assertThat(sink.values).isEmpty();
        now.set(210);
        pending.complete(result);
        assertThat(observed.toCompletableFuture().join()).isSameAs(result);
        verify(original).invoke(same(INPUT),same(OPTIONS));
        assertThat(sink.values).containsExactly(new TrustedExecution.TrustedLlmCompletion("COMPLETED",200));
        assertThat(sink.calls).containsExactly(new TrustedExecution.TrustedLlmCall(null,null,null,false));
    }
    @Test void originalExceptionIdentityAndFailedDurationSurviveObserverFailure()throws Exception {
        var original=model();var expected=new IllegalStateException("original failure");doThrow(expected).when(original).invoke(INPUT, OPTIONS);
        var sink=new Recording();var now=new AtomicLong();var wrapped=new NativeModelMeterObservation(original,sink,()->now.getAndAdd(40));
        assertThatThrownBy(()->invoke(wrapped)).isSameAs(expected);assertThat(sink.values).containsExactly(new TrustedExecution.TrustedLlmCompletion("FAILED",40));
        var broken=mock(NativeExecutionMeter.class);when(broken.beginLlm(any())).thenThrow(new AssertionError("observer only"));
        assertThatThrownBy(()->invoke(new NativeModelMeterObservation(original,broken))).isSameAs(expected);
        var finishBroken=mock(NativeExecutionMeter.class);when(finishBroken.beginLlm(any())).thenReturn(c->{throw new AssertionError("finish only");});
        assertThatThrownBy(()->invoke(new NativeModelMeterObservation(original,finishBroken))).isSameAs(expected);
    }
    static final class ClosingIterator implements Iterator<AssistantMessageChunk>,AutoCloseable {
        final AtomicInteger closes=new AtomicInteger();boolean next=true;RuntimeException failure;Exception closeFailure;
        public boolean hasNext(){if(failure!=null)throw failure;return next;}
        public AssistantMessageChunk next(){if(!next)throw new NoSuchElementException();next=false;return null;}
        public void close()throws Exception{closes.incrementAndGet();if(closeFailure!=null)throw closeFailure;}
    }
    @Test void streamMeasuresConsumptionNotCreationAndFinishesOnlyOnce()throws Exception {
        var original=model();var iterator=new ClosingIterator();doReturn(iterator).when(original).stream(INPUT, OPTIONS);
        var sink=new Recording();var now=new AtomicLong(1);var observed=stream(new NativeModelMeterObservation(original,sink,now::get));
        assertThat(sink.values).isEmpty();now.set(1001);assertThat(observed.hasNext()).isTrue();observed.next();assertThat(sink.values).isEmpty();
        assertThat(observed.hasNext()).isFalse();observed.hasNext();((AutoCloseable)observed).close();((AutoCloseable)observed).close();
        assertThat(iterator.closes).hasValue(1);assertThat(sink.values).containsExactly(new TrustedExecution.TrustedLlmCompletion("COMPLETED",1000));
        assertThat(sink.calls.get(0).stream()).isTrue();
    }
    @Test void iteratorFailureAndEarlyCloseKeepOriginalExceptionsAndNeverDuplicate()throws Exception {
        var original=model();var iterator=new ClosingIterator();var failure=new IllegalStateException("iteration");iterator.failure=failure;
        doReturn(iterator).when(original).stream(INPUT, OPTIONS);var sink=new Recording();var now=new AtomicLong();
        var observed=stream(new NativeModelMeterObservation(original,sink,()->now.getAndAdd(100)));
        assertThatThrownBy(observed::hasNext).isSameAs(failure);((AutoCloseable)observed).close();assertThat(sink.values).hasSize(1);assertThat(sink.values.get(0).outcome()).isEqualTo("FAILED");
        var early=new ClosingIterator();var closeFailure=new Exception("close");early.closeFailure=closeFailure;doReturn(early).when(original).stream(INPUT, OPTIONS);
        var earlySink=new Recording();var earlyObserved=stream(new NativeModelMeterObservation(original,earlySink));
        assertThatThrownBy(()->((AutoCloseable)earlyObserved).close()).isSameAs(closeFailure);assertThat(earlySink.values).hasSize(1);assertThat(earlySink.values.get(0).outcome()).isEqualTo("FAILED");
    }
    @Test void concurrentEofAndCloseFinishOnce()throws Exception {
        var original=model();var iterator=new ClosingIterator();iterator.next=false;doReturn(iterator).when(original).stream(INPUT, OPTIONS);
        var sink=new Recording();var observed=stream(new NativeModelMeterObservation(original,sink));var pool=Executors.newFixedThreadPool(2);var start=new CountDownLatch(1);
        try {
            var eof=pool.submit(()->{start.await();observed.hasNext();return null;});var close=pool.submit(()->{start.await();((AutoCloseable)observed).close();return null;});start.countDown();
            eof.get(5,TimeUnit.SECONDS);close.get(5,TimeUnit.SECONDS);assertThat(sink.values).hasSize(1);assertThat(iterator.closes).hasValue(1);
        }finally{pool.shutdownNow();}
    }
    @Test void reversedOrFailingClockNeverFabricatesZeroAndBusinessStillReturns()throws Exception {
        var original=model();var result=mock(AssistantMessage.class);doReturn(CompletableFuture.completedFuture(result)).when(original).invoke(INPUT, OPTIONS);var sink=new Recording();var now=new AtomicLong(50);
        var wrapped=new NativeModelMeterObservation(original,sink,()->now.getAndAdd(-10));assertThat(invoke(wrapped)).isSameAs(result);assertThat(sink.values).isEmpty();
        assertThat(invoke(new NativeModelMeterObservation(original,sink,()->{throw new AssertionError("clock");}))).isSameAs(result);assertThat(sink.values).isEmpty();
    }
    @Test void imageGenerationUsesOriginalClientWithoutTextMeasurements() {
        var client=mock(Model.ModelClient.class);
        var sink=new Recording();
        var wrapped=new NativeModelMeterObservation(new Model(client),sink);
        var image=CompletableFuture.completedFuture(mock(ImageGenerationResponse.class));
        when(client.generateImage(anyList(),any())).thenReturn(image);
        assertThat(wrapped.generateImage(List.of(new UserMessage("image")))).isSameAs(image);
        assertThat(sink.values).isEmpty();
        assertThat(sink.calls).isEmpty();
    }
    @Test void streamCreationFailureNullAndSuccessfulObserverFailurePreserveBusiness()throws Exception {
        var original=model();var expected=new IllegalStateException("stream creation");doThrow(expected).when(original).stream(INPUT, OPTIONS);var sink=new Recording();
        assertThatThrownBy(()->stream(new NativeModelMeterObservation(original,sink))).isSameAs(expected);assertThat(sink.values).hasSize(1);assertThat(sink.values.get(0).outcome()).isEqualTo("FAILED");
        doReturn(null).when(original).stream(INPUT, OPTIONS);var nullSink=new Recording();assertThat(stream(new NativeModelMeterObservation(original,nullSink))).isNull();assertThat(nullSink.values).hasSize(1);
        var finishBroken=mock(NativeExecutionMeter.class);when(finishBroken.beginLlm(any())).thenReturn(c->{throw new AssertionError("finish only");});
        var response=mock(AssistantMessage.class);doReturn(CompletableFuture.completedFuture(response)).when(original).invoke(INPUT, OPTIONS);
        assertThat(invoke(new NativeModelMeterObservation(original,finishBroken))).isSameAs(response);
    }

}
