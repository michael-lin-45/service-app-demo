package com.bankdemo.jiuwen.result.meter;

import com.openjiuwen.core.foundation.llm.Model;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.sdk.trace.ReadableSpan;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

/** One-call opaque admission issued at the bank's existing live model lease; never from an input map. */
public final class WorkflowCallAdmission implements AutoCloseable {
    public enum Role {
        ROUTING("layered-routing.model"), TRANSFER("bank.transfer.understanding.model"),
        WEALTH_FILTER("bank.wealth-filter.understanding.model"),
        PRODUCT_EXTRACT("product.extract.model"), PRODUCT_INTERPRET("product.interpret.model");
        private final String operation;
        Role(String operation){this.operation=operation;}
        public static Optional<Role> forOperation(String operation){return Arrays.stream(values()).filter(r->r.operation.equals(operation)).findFirst();}
    }
    private final Model rawModel;
    private final Span modelSpan;
    private final Role role;
    private final String modelName;
    private final TrustedExecution.P05RequestContext request;
    private final BooleanSupplier leaseLive;
    private final AtomicBoolean closed=new AtomicBoolean();
    private final AtomicReference<String> executionOwner=new AtomicReference<>();
    private WorkflowCallAdmission(Model rawModel,Span span,Role role,String modelName,
            TrustedExecution.P05RequestContext request,BooleanSupplier leaseLive){
        this.rawModel=rawModel;this.modelSpan=span;this.role=role;this.modelName=modelName;this.request=request;this.leaseLive=leaseLive;
    }
    /** Empty means no witness admission, not a model/business error. Requires an actual SDK recording model span. */
    public static Optional<WorkflowCallAdmission> admit(Model rawModel,Span span,Role role,
            TrustedExecution.P05RequestContext request,BooleanSupplier leaseLive){
        try {
            if(rawModel==null||rawModel.getModelConfig()==null||span==null||role==null||request==null||leaseLive==null)return Optional.empty();
            var candidate=new WorkflowCallAdmission(rawModel,span,role,rawModel.getModelConfig().getModelName(),request,leaseLive);
            return candidate.eligible(rawModel,request,span.getSpanContext(),TrustedExecution.currentAgent(),candidate.modelName)
                    ?Optional.of(candidate):Optional.empty();
        }catch(RuntimeException unavailable){return Optional.empty();}
    }
    private boolean eligible(Model original,TrustedExecution.P05RequestContext p,SpanContext sc,
            TrustedExecution.AgentExecutionIdentity agent,String dispatchedModel){
        try {
            if(closed.get()||!leaseLive.getAsBoolean()||rawModel!=original||agent!=null||TrustedExecution.currentAgent()!=null
                    ||!Objects.equals(request,p)||!Objects.equals(request,TrustedExecution.currentP05Request())
                    ||!nonblank(request.sessionId())||!nonblank(request.turnId())||!nonblank(request.requestId())
                    ||!modelSpan.isRecording()||!(modelSpan instanceof ReadableSpan readable)||readable.toSpanData().hasEnded()
                    ||Span.current()!=modelSpan||!modelSpan.getSpanContext().isValid()||!modelSpan.getSpanContext().equals(sc)
                    ||!Objects.equals(request.traceId(),sc.getTraceId())||!role.operation.equals(readable.getName())
                    ||!"chat".equals(readable.getAttribute(AttributeKey.stringKey("gen_ai.operation.name")))
                    ||!nonblank(modelName)||!Objects.equals(modelName,dispatchedModel)
                    ||!Objects.equals(modelName,rawModel.getModelConfig().getModelName())
                    ||!Objects.equals(modelName,readable.getAttribute(AttributeKey.stringKey("gen_ai.request.model"))))return false;
            return true;
        }catch(RuntimeException unavailable){return false;}
    }
    private static boolean nonblank(String s){return s!=null&&!s.isBlank()&&s.length()<=256;}
    boolean claim(Model original,TrustedExecution.P05RequestContext p,SpanContext sc,
            TrustedExecution.AgentExecutionIdentity agent,String dispatchedModel,String actualExecutionId){
        return actualExecutionId!=null&&executionOwner.compareAndSet(null,actualExecutionId)
                &&eligible(original,p,sc,agent,dispatchedModel);
    }
    boolean matches(Model original,TrustedExecution.P05RequestContext p,SpanContext sc,
            TrustedExecution.AgentExecutionIdentity agent,String dispatchedModel,String actualExecutionId){
        return actualExecutionId!=null&&actualExecutionId.equals(executionOwner.get())&&eligible(original,p,sc,agent,dispatchedModel);
    }
    @Override public void close(){closed.set(true);}
}
