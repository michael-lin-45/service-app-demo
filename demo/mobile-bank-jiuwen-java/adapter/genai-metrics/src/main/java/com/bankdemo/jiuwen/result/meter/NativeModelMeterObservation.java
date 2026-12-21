package com.bankdemo.jiuwen.result.meter;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.modelclients.ProviderHttpExchange;
import com.openjiuwen.core.foundation.llm.schema.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;
import java.util.function.LongSupplier;

/** Observation-only duration at the actual synchronous text Model boundary. No global SDK or factory mutation. */
public final class NativeModelMeterObservation extends Model {
    private final Model original;
    private final NativeExecutionMeter meter;
    private final LongSupplier clock;
    private final boolean providerOnly;
    private final java.util.function.Consumer<FirstOutput> firstOutputSink;
    private final boolean workflowMode;
    private final WorkflowCallAdmission workflowAdmission;

    /** Typed observation only. No Span, Session or arbitrary response-map mutation. */
    public record FirstOutput(String sourceVersion,String firstOutputKind,String modelExecutionId,String model,
            long dispatchMonotonicNanos,long dispatchEpochNanos,long firstOutputMonotonicNanos,
            long elapsedNanos,long firstOutputEpochNanos,
            TrustedExecution.AgentExecutionIdentity agent,TrustedExecution.P05RequestContext request,
            io.opentelemetry.api.trace.SpanContext spanContext) { }

    public NativeModelMeterObservation(Model original, NativeExecutionMeter meter) {
        this(original, meter, System::nanoTime);
    }
    NativeModelMeterObservation(Model original, NativeExecutionMeter meter, LongSupplier clock) {
        this(original,meter,clock,false);
    }
    private NativeModelMeterObservation(Model original, NativeExecutionMeter meter, LongSupplier clock, boolean providerOnly) {
        this(original,meter,clock,providerOnly,value->{});
    }
    private NativeModelMeterObservation(Model original, NativeExecutionMeter meter, LongSupplier clock, boolean providerOnly,
            java.util.function.Consumer<FirstOutput> firstOutputSink) {
        this(original,meter,clock,providerOnly,firstOutputSink,false,null);
    }
    private NativeModelMeterObservation(Model original, NativeExecutionMeter meter, LongSupplier clock, boolean providerOnly,
            java.util.function.Consumer<FirstOutput> firstOutputSink,boolean workflowMode,WorkflowCallAdmission admission) {
        super(Objects.requireNonNull(original));
        this.original=original; this.meter=Objects.requireNonNull(meter); this.clock=Objects.requireNonNull(clock);
        this.providerOnly=providerOnly;
        this.firstOutputSink=Objects.requireNonNull(firstOutputSink);
        this.workflowMode=workflowMode;this.workflowAdmission=admission;
    }
    /** Only a dispatch admitted by the original Core text HTTP client arms the measurement. */
    public static NativeModelMeterObservation actualProvider(Model original, NativeExecutionMeter meter) {
        return new NativeModelMeterObservation(original,meter,System::nanoTime,true);
    }
    public static NativeModelMeterObservation actualProvider(Model original, NativeExecutionMeter meter,
            java.util.function.Consumer<FirstOutput> sink) {
        return new NativeModelMeterObservation(original,meter,System::nanoTime,true,sink);
    }
    /** Explicit independent Workflow mode. Missing/invalid admission omits witness; never falls back to Agent mode. */
    public static NativeModelMeterObservation actualWorkflowProvider(Model original,NativeExecutionMeter meter,
            WorkflowCallAdmission admission,java.util.function.Consumer<FirstOutput> sink){
        return new NativeModelMeterObservation(original,meter,System::nanoTime,true,sink,true,admission);
    }
    private <T> T observe(Attempt attempt, Supplier<T> call) {
        return providerOnly ? ProviderHttpExchange.observe(attempt.exchangeObserver, null, call) : call.get();
    }

    private Attempt begin(boolean stream) {
        if(providerOnly)return new Attempt(null,0,stream);
        try {
            var measurement=meter.beginLlm(new TrustedExecution.TrustedLlmCall(null,null,null,stream));
            long started=clock.getAsLong();if(measurement!=null)measurement.startedAt(started);
            return new Attempt(measurement,started,stream);
        } catch(Throwable observationUnavailable) { return new Attempt(null,0,stream); }
    }
    private String failureOutcome(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        return providerOnly && (failure instanceof java.util.concurrent.CancellationException
                || failure instanceof InterruptedException || Thread.currentThread().isInterrupted())
                ? TrustedExecution.CANCELLED : TrustedExecution.FAILED;
    }
    private final class Attempt {
        private volatile NativeExecutionMeter.LlmMeasurement measurement;
        private long start;
        private long epoch;
        private String modelExecutionId,modelName;
        private boolean workflowClaimed;
        private final io.opentelemetry.api.trace.SpanContext modelSpan = io.opentelemetry.api.trace.Span.current().getSpanContext();
        private final AtomicBoolean armed=new AtomicBoolean();
        private final AtomicBoolean finished=new AtomicBoolean();
        private final AtomicBoolean firstOutput=new AtomicBoolean();
        private final boolean stream;
        private final TrustedExecution.AgentExecutionIdentity agent = TrustedExecution.currentAgent();
        private final TrustedExecution.P05RequestContext request = TrustedExecution.currentP05Request();
        private final ProviderHttpExchange.Observer exchangeObserver = new ProviderHttpExchange.Observer() {
            @Override
            public void dispatched(String model) {
                arm(model, stream);
            }

            @Override
            public void started(ProviderHttpExchange.Identity identity) {
                // The transport identity already carries the original start clocks.
            }

            @Override
            public void ended(ProviderHttpExchange.Identity identity, ProviderHttpExchange.Outcome outcome, String reason,
                              long epochMillis, long monotonicNanos) {
                var current = measurement;
                if (current != null) {
                    current.providerExchange(new TrustedExecution.ProviderExchangeObservation(
                            identity.id(), identity.model(), outcome.name(), reason, identity.epochMillis(),
                            identity.monotonicNanos(), epochMillis, monotonicNanos));
                }
            }
        };

        Attempt(NativeExecutionMeter.LlmMeasurement measurement, long start, boolean stream) {
            this.measurement = measurement;
            this.start = start;
            this.stream = stream;
        }

        void arm(String model,boolean stream) {
            if(!armed.compareAndSet(false,true))return;
            try {
                start=clock.getAsLong();
                var wall=java.time.Instant.now();
                epoch=Math.addExact(Math.multiplyExact(wall.getEpochSecond(),1_000_000_000L),wall.getNano());
                modelExecutionId=java.util.UUID.randomUUID().toString();modelName=model;
                if(workflowMode&&workflowAdmission!=null)workflowClaimed=workflowAdmission.claim(original,request,modelSpan,agent,modelName,modelExecutionId);
                measurement=meter.beginLlm(new TrustedExecution.TrustedLlmCall(null,null,model,stream,
                        modelExecutionId,agent,request));
                if(measurement!=null) {
                    measurement.providerStartedAt(start,epoch);
                }
            } catch(Throwable observationUnavailable) { /* Preserve the original HTTP call on SDK failure. */ }
        }
        void output(AssistantMessage result) {
            if(measurement==null||result==null||finished.get())return;
            try {
                var metadata = result.getUsageMetadata();
                var usage = metadata == null ? null : metadata.getProviderTokenUsage();
                if (usage != null) {
                    measurement.providerUsage(new TrustedExecution.TrustedProviderUsage(
                            usage.sourceVersion(), usage.responseId(), usage.inputState(), usage.inputTokens(),
                            usage.outputState(), usage.outputTokens()));
                }
            } catch (RuntimeException observationUnavailable) {
                // Usage observation must preserve the original response.
            }
            try {
                // Same effective event for histogram and witness; never a synchronous full reply.
                String kind=result.getContent() instanceof String text&&!text.isBlank()?"TEXT":null;
                if(kind==null&&result.getToolCalls()!=null)for(var tool:result.getToolCalls()) {
                    if(tool!=null&&((tool.getName()!=null&&!tool.getName().isBlank())
                            ||(tool.getArguments()!=null&&!tool.getArguments().isBlank()))){kind="TOOL_CALL";break;}
                }
                boolean effective=stream&&kind!=null;
                if(effective&&firstOutput.compareAndSet(false,true)) {
                    long at=clock.getAsLong();measurement.firstOutput(at);
                    boolean agentEligible=!workflowMode&&request!=null&&agent!=null&&modelSpan.isValid()
                            &&Objects.equals(request.traceId(),modelSpan.getTraceId())
                            &&request.requestId()!=null&&!request.requestId().isBlank()
                            &&request.sessionId()!=null&&!request.sessionId().isBlank()&&request.turnId()!=null&&!request.turnId().isBlank()
                            &&agent.agentId()!=null&&!agent.agentId().isBlank()&&agent.executionId()!=null&&!agent.executionId().isBlank()
                            &&Objects.equals(request.sessionId(),agent.sessionId())&&Objects.equals(request.turnId(),agent.inputTurnId());
                    boolean workflowEligible=workflowMode&&workflowClaimed&&workflowAdmission!=null
                            &&workflowAdmission.matches(original,request,modelSpan,agent,modelName,modelExecutionId);
                    if(providerOnly&&(agentEligible||workflowEligible))try {
                        long elapsed=Math.subtractExact(at,start);
                        if(elapsed>=0)firstOutputSink.accept(new FirstOutput("PROVIDER_STREAM_FIRST_EFFECTIVE_OUTPUT_V1",kind,
                                modelExecutionId,modelName,start,epoch,at,elapsed,Math.addExact(epoch,elapsed),agent,request,modelSpan));
                    } catch(RuntimeException observationUnavailable) { /* Typed sink is observation only. */ }
                }
            } catch(Throwable observationUnavailable) { /* Preserve original message/chunk. */ }
        }
        void finish(String outcome) {
            if(!finished.compareAndSet(false,true)||measurement==null) return;
            try {
                long elapsed=Math.subtractExact(clock.getAsLong(),start);
                if(elapsed>=0) measurement.finish(new TrustedExecution.TrustedLlmCompletion(outcome,elapsed));
            } catch(Throwable observationUnavailable) { /* Missing observation must not change the original result. */ }
        }
    }
    @Override
    public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options) {
        var attempt = begin(false);
        try {
            return observe(attempt, () -> original.invoke(messages, options)).whenComplete((result, failure) -> {
                if (failure == null) {
                    attempt.output(result);
                    attempt.finish(TrustedExecution.COMPLETED);
                } else {
                    attempt.finish(failureOutcome(failure));
                }
            });
        } catch (RuntimeException | Error failure) {
            attempt.finish(failureOutcome(failure));
            throw failure;
        }
    }

    @Override
    public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages, ModelInvokeOptions options) {
        var attempt = begin(true);
        try {
            var iterator = observe(attempt, () -> original.stream(messages, options));
            if (iterator == null) {
                attempt.finish(TrustedExecution.FAILED);
                return null;
            }
            return new MeasuredIterator(iterator, attempt);
        } catch (RuntimeException | Error failure) {
            attempt.finish(failureOutcome(failure));
            throw failure;
        }
    }

    private final class MeasuredIterator implements Iterator<AssistantMessageChunk>,AutoCloseable {
        private final Iterator<AssistantMessageChunk> originalIterator;
        private final Attempt attempt;
        private final AtomicBoolean closed=new AtomicBoolean();
        MeasuredIterator(Iterator<AssistantMessageChunk> originalIterator,Attempt attempt) {this.originalIterator=originalIterator;this.attempt=attempt;}
        @Override public boolean hasNext() {
            try {boolean next=originalIterator.hasNext();if(!next) attempt.finish(TrustedExecution.COMPLETED);return next;}
            catch(RuntimeException|Error failure) {attempt.finish(failureOutcome(failure));throw failure;}
        }
        @Override public AssistantMessageChunk next() {
            try {var chunk=originalIterator.next();attempt.output(chunk);return chunk;}
            catch(NoSuchElementException exhausted) {attempt.finish(TrustedExecution.COMPLETED);throw exhausted;}
            catch(RuntimeException|Error failure) {attempt.finish(failureOutcome(failure));throw failure;}
        }
        @Override public void remove() {originalIterator.remove();}
        @Override public void close() throws Exception {
            if(!closed.compareAndSet(false,true)) return;
            try {if(originalIterator instanceof AutoCloseable closeable) closeable.close();attempt.finish(providerOnly?TrustedExecution.CANCELLED:TrustedExecution.COMPLETED);}
            catch(Exception|Error failure) {attempt.finish(failureOutcome(failure));throw failure;}
        }
    }
}
