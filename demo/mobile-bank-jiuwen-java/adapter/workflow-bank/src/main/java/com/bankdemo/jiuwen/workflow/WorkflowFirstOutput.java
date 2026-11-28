package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.NativeModelMeterObservation.FirstOutput;
import com.bankdemo.jiuwen.result.meter.TrustedExecution;
import com.openjiuwen.core.foundation.llm.Model;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.sdk.trace.ReadableSpan;
import java.time.Duration;
import java.util.Set;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** A lease created only at the four owned model call sites, never from client metadata. */
final class WorkflowFirstOutput {
    private static final ContextKey<Target> KEY=ContextKey.named("bank-owned-model-call");
    private static final Set<String> MODEL_NAMES=Set.of("layered-routing.model","bank.transfer.understanding.model",
            "bank.wealth-filter.understanding.model","product.extract.model","product.interpret.model");
    interface Lease extends AutoCloseable {void close();}
    static Lease bind(Span span,Model model,long deadline) {
        var target=new Target(span,model,deadline,TrustedExecution.currentP05Request());
        var scope=Context.current().with(KEY,target).makeCurrent();
        return ()->{target.live.set(false);scope.close();};
    }
    static Target current(){return Context.current().get(KEY);}
    static long understandingDeadline(Model model,String role){
        Duration budget=model instanceof WorkflowModelFactory.ProviderStreamOptIn on?on.understandingBudget(role):Duration.ofSeconds(30);
        return System.nanoTime()+budget.toNanos();
    }
    static final class Target {
        final Span span;final Model model;final long deadline;final TrustedExecution.P05RequestContext request;
        final AtomicBoolean live=new AtomicBoolean(true),written=new AtomicBoolean();
        private Target(Span span,Model model,long deadline,TrustedExecution.P05RequestContext request){this.span=span;this.model=model;this.deadline=deadline;this.request=request;}
        Duration remaining(){long n=deadline-System.nanoTime();if(!live.get()||n<=0)throw new IllegalStateException("MODEL_ROLE_BUDGET_EXPIRED");return Duration.ofNanos(n);}
        void observed(FirstOutput w){
            try {
                if(w==null||!live.get()||span==null||!span.isRecording()||!(span instanceof ReadableSpan read)
                        ||read.toSpanData().hasEnded()||!MODEL_NAMES.contains(read.getName())||request==null||!Objects.equals(request,w.request())
                        ||!span.getSpanContext().equals(w.spanContext())||!request.traceId().equals(w.spanContext().getTraceId())
                        ||!"chat".equals(read.getAttribute(AttributeKey.stringKey("gen_ai.operation.name")))
                        ||!Objects.equals(w.model(),read.getAttribute(AttributeKey.stringKey("gen_ai.request.model")))
                        ||!"PROVIDER_STREAM_FIRST_EFFECTIVE_OUTPUT_V1".equals(w.sourceVersion())
                        ||!Set.of("TEXT","TOOL_CALL").contains(w.firstOutputKind())
                        ||w.modelExecutionId()==null||!w.modelExecutionId().matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                        ||w.dispatchEpochNanos()<=0||w.firstOutputEpochNanos()<=0||w.elapsedNanos()<0
                        ||Math.subtractExact(w.firstOutputMonotonicNanos(),w.dispatchMonotonicNanos())!=w.elapsedNanos()
                        ||Math.addExact(w.dispatchEpochNanos(),w.elapsedNanos())!=w.firstOutputEpochNanos()
                        ||!written.compareAndSet(false,true))return;
                span.setAttribute("bank.model.first_output.source",w.sourceVersion());
                span.setAttribute("bank.model.first_output.kind",w.firstOutputKind());
                span.setAttribute("bank.model.execution_id",w.modelExecutionId());
                span.setAttribute("bank.model.dispatch.epoch_ns",w.dispatchEpochNanos());
                span.setAttribute("bank.model.first_output.epoch_ns",w.firstOutputEpochNanos());
                span.setAttribute("bank.model.time_to_first_output_ns",w.elapsedNanos());
                span.setAttribute("llm.first_token_time",w.firstOutputEpochNanos()/1_000_000L);
                span.setAttribute("gen_ai.client.operation.time_to_first_chunk_ms",w.elapsedNanos()/1_000_000L);
                span.setAttribute("bank.model.first_output.session_id",request.sessionId());
                span.setAttribute("bank.model.first_output.turn_id",request.turnId());
                span.setAttribute("bank.model.first_output.request_id",request.requestId());
            }catch(RuntimeException unavailable){/* Invalid/missing evidence never changes the model result. */}
        }
    }
}
