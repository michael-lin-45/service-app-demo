package com.bankdemo.jiuwen.workflow;
import com.bankdemo.jiuwen.result.meter.*;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.*;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.common.AttributeKey;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
class WorkflowFirstOutputTest {
 Model raw(){return new Model((Model.ModelClient)(m,o)->CompletableFuture.completedFuture(new AssistantMessage("fixture")));}
 @Test void defaultOffGeneralRetryRemainsTwoAndOnZero()throws Exception{
  try(var off=new WorkflowGenAiOwner(TtftMeterFixture.create(),false);var on=new WorkflowGenAiOwner(TtftMeterFixture.create(),true)){
   var a=WorkflowModelFactory.configured("http://127.0.0.1:1/v1","fixture","fixture",off::observe).get();
   var b=WorkflowModelFactory.configured("http://127.0.0.1:1/v1","fixture","fixture",on::observe).get();
   assertEquals(2,a.getModelClientConfig().getMaxRetries());assertEquals(0,b.getModelClientConfig().getMaxRetries());
  }
 }
 @Test void routingAndProductAlreadyZeroStayZero()throws Exception{
  var env=new org.springframework.mock.env.MockEnvironment();
  try(var on=new WorkflowGenAiOwner(TtftMeterFixture.create(),true)){
   assertEquals(0,WorkflowModelFactory.routing(env,"routing","http://127.0.0.1:1/v1","fixture","fixture",on::observe).get().getModelClientConfig().getMaxRetries());
   assertEquals(0,WorkflowModelFactory.productRole(env,"param-extract","http://127.0.0.1:1/v1","fixture","fixture",on::observe).get().getModelClientConfig().getMaxRetries());
  }
 }
 @Test void freshLeaseUsesCurrentDeadlineAndRestores(){
  var m=raw();try(var a=WorkflowFirstOutput.bind(null,m,System.nanoTime()+TimeUnit.SECONDS.toNanos(2))){
   assertTrue(WorkflowFirstOutput.current().remaining().toMillis()>1500);
  }assertNull(WorkflowFirstOutput.current());
  try(var b=WorkflowFirstOutput.bind(null,m,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(50))){assertTrue(WorkflowFirstOutput.current().remaining().toMillis()<=50);}
 }
 @Test void missingLeaseKeepsOriginalSingleInvokeWithoutWitness(){
  try(var on=new WorkflowGenAiOwner(TtftMeterFixture.create(),true)){
   assertEquals("fixture",on.observe(raw()).invoke(List.of(new UserMessage("fixture"))).toCompletableFuture().join().getContentAsString());
   assertTrue(on.modelObservations().isEmpty());
  }
 }
 @Test void arbitraryRootEndedAndWrongIdentityCannotReceiveNineAttributes()throws Exception{
  var exporter=InMemorySpanExporter.create();try(var provider=SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()){
   var tracer=provider.get("fixture");
   for(String name:List.of("root","bank.transfer.understanding.model")){
    Span span=tracer.spanBuilder(name).setAttribute("gen_ai.operation.name","chat").setAttribute("gen_ai.request.model","fixture").startSpan();
    var request=new TrustedExecution.P05RequestContext("s","t","r",span.getSpanContext().getTraceId());
    try(var scope=span.makeCurrent();var p=TrustedExecution.bindP05Request(request);var lease=WorkflowFirstOutput.bind(span,raw(),System.nanoTime()+1_000_000_000L)){
     var target=WorkflowFirstOutput.current();if(!name.equals("root"))span.end();
     target.observed(new NativeModelMeterObservation.FirstOutput("PROVIDER_STREAM_FIRST_EFFECTIVE_OUTPUT_V1","TEXT",UUID.randomUUID().toString(),"fixture",10,100,20,10,110,null,request,span.getSpanContext()));
    }span.end();
   }
   assertTrue(exporter.getFinishedSpanItems().stream().allMatch(s->s.getAttributes().get(AttributeKey.stringKey("bank.model.first_output.source"))==null));
  }
 }
 @Test void conflictingIdentityOrClockOrModelNeverWrites()throws Exception{
  try(var provider=SdkTracerProvider.builder().build()){
   var tracer=provider.get("fixture");
   for(String invalid:List.of("trace","clock","model","source","closed")){
    Span s=tracer.spanBuilder("product.extract.model").setAttribute("gen_ai.operation.name","chat").setAttribute("gen_ai.request.model","fixture").startSpan();
    var p=new TrustedExecution.P05RequestContext("s","t","r",s.getSpanContext().getTraceId());
    try(var scope=s.makeCurrent();var p05=TrustedExecution.bindP05Request(p)){
     var lease=WorkflowFirstOutput.bind(s,raw(),System.nanoTime()+1_000_000_000L);var target=WorkflowFirstOutput.current();if(invalid.equals("closed"))lease.close();
     var wp=invalid.equals("trace")?new TrustedExecution.P05RequestContext("s","other","r",p.traceId()):p;
     target.observed(new NativeModelMeterObservation.FirstOutput(invalid.equals("source")?"unknown":"PROVIDER_STREAM_FIRST_EFFECTIVE_OUTPUT_V1","TEXT",UUID.randomUUID().toString(),invalid.equals("model")?"other":"fixture",10,100,20,10,invalid.equals("clock")?111:110,null,wp,s.getSpanContext()));
     assertNull(((io.opentelemetry.sdk.trace.ReadableSpan)s).getAttribute(AttributeKey.stringKey("bank.model.first_output.source")));
     if(!invalid.equals("closed"))lease.close();
    }finally{s.end();}
   }
  }
 }
 @Test void sameObservedModelGetsFreshBudgetForEachCall()throws Exception{
  class Chunks implements Iterator<AssistantMessageChunk>,AutoCloseable{
   boolean consumed,closed;public boolean hasNext(){return !consumed&&!closed;}
   public AssistantMessageChunk next(){try{Thread.sleep(60);}catch(InterruptedException e){throw new RuntimeException(e);}consumed=true;return AssistantMessageChunk.builder().content("fixture").build();}
   public void close(){closed=true;}
  }
  Model.ModelClient client=new Model.ModelClient(){public CompletionStage<AssistantMessage> invoke(List<BaseMessage> m,com.openjiuwen.core.foundation.llm.ModelInvokeOptions o){throw new AssertionError("no sync fallback");}public Iterator<AssistantMessageChunk> stream(List<BaseMessage> m,com.openjiuwen.core.foundation.llm.ModelInvokeOptions o){return new Chunks();}};
  var model=new Model(client,ModelClientConfig.builder().clientProvider("openai").apiBase("http://127.0.0.1:1").apiKey("fixture").maxRetries(0).build(),ModelRequestConfig.builder().modelName("fixture").build());
  try(var owner=new WorkflowGenAiOwner(TtftMeterFixture.create(),true)){
   var observed=owner.observe(model);
   try(var first=WorkflowFirstOutput.bind(null,observed,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(15))){var failure=assertThrows(Exception.class,()->observed.invoke(List.of(new UserMessage("a"))).toCompletableFuture().get(1,TimeUnit.SECONDS));
    if(failure instanceof ExecutionException){assertInstanceOf(TimeoutException.class,failure.getCause());assertEquals("STREAM_DEADLINE",failure.getCause().getMessage());}
    else {assertInstanceOf(IllegalStateException.class,failure);assertEquals("MODEL_ROLE_BUDGET_EXPIRED",failure.getMessage());}}
   try(var second=WorkflowFirstOutput.bind(null,observed,System.nanoTime()+TimeUnit.SECONDS.toNanos(1))){assertEquals("fixture",observed.invoke(List.of(new UserMessage("b"))).toCompletableFuture().get(1,TimeUnit.SECONDS).getContentAsString());}
  }
 }
}
