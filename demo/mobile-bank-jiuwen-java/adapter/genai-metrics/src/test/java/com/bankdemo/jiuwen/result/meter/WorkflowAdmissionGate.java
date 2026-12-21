package com.bankdemo.jiuwen.result.meter;
import com.openjiuwen.core.foundation.llm.*;
import com.openjiuwen.core.foundation.llm.schema.*;
import com.openjiuwen.core.foundation.llm.modelclients.ProviderDispatchFixture;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import java.time.Duration;
import static com.bankdemo.jiuwen.result.meter.StreamAdapterGate.*;

/** Actual producer APIs + actual SDK model spans, unit dispatch/memory iterator only. */
public final class WorkflowAdmissionGate {
 static final List<String> results=new ArrayList<>();
 interface Work{void run()throws Exception;}
 static void test(String n,Work w)throws Exception{w.run();results.add(n);System.out.println("WORKFLOW_GATE "+n+" OK");}
 static final class Fixture implements AutoCloseable {
  final SdkTracerProvider provider=SdkTracerProvider.builder().build();
  final Span span;final TrustedExecution.P05RequestContext p;
  final Spy meter=new Spy();final List<NativeModelMeterObservation.FirstOutput> seen=new CopyOnWriteArrayList<>();
  final AtomicBoolean live=new AtomicBoolean(true),dispatch=new AtomicBoolean(true);final AtomicInteger streams=new AtomicInteger(),invokes=new AtomicInteger();
  final Model raw;
  Fixture(String operation){
   span=provider.get("workflow-admission-fixture").spanBuilder(operation).setAttribute("gen_ai.operation.name","chat").setAttribute("gen_ai.request.model","unit-fixture").startSpan();
   p=new TrustedExecution.P05RequestContext("s-fixture",UUID.randomUUID().toString(),UUID.randomUUID().toString(),span.getSpanContext().getTraceId());
   raw=newRaw();
  }
  Model newRaw(){
   Model.ModelClient client=new Model.ModelClient(){
    public CompletionStage<AssistantMessage> invoke(List<BaseMessage> m,ModelInvokeOptions o){invokes.incrementAndGet();ProviderDispatchFixture.dispatch("unit-fixture");return CompletableFuture.completedFuture(new AssistantMessage("original sync"));}
    public Iterator<AssistantMessageChunk> stream(List<BaseMessage> m,ModelInvokeOptions o){streams.incrementAndGet();if(dispatch.get())ProviderDispatchFixture.dispatch("unit-fixture");return new Chunks(List.of(chunk(""),chunk("first"),chunk("later")));}
   };
   return new Model(client,ModelClientConfig.builder().clientProvider("openai").apiBase("http://unused").apiKey("fixture").maxRetries(0).build(),ModelRequestConfig.builder().modelName("unit-fixture").build());
  }
  WorkflowCallAdmission admission(){return WorkflowCallAdmission.admit(raw,span,WorkflowCallAdmission.Role.forOperation(((io.opentelemetry.sdk.trace.ReadableSpan)span).getName()).orElseThrow(),p,live::get).orElseThrow();}
  void bound(Work w)throws Exception{try(var s=span.makeCurrent();var q=TrustedExecution.bindP05Request(p)){w.run();}}
  NativeModelMeterObservation observed(Model model,WorkflowCallAdmission a){return NativeModelMeterObservation.actualWorkflowProvider(model,meter,a,seen::add);}
  void consume(Model model){var it=model.stream(MESSAGES,OPTIONS);while(it.hasNext())it.next();try{((AutoCloseable)it).close();}catch(Exception e){throw new RuntimeException(e);}}
  public void close(){span.end();provider.close();}
 }
 public static void main(String[] args)throws Exception {
  test("opaque-no-public-constructor",()->require(WorkflowCallAdmission.class.getConstructors().length==0,"no public admission constructor"));
  test("all-five-explicit-roles-no-agent",()->{
   for(String op:List.of("layered-routing.model","bank.transfer.understanding.model","bank.wealth-filter.understanding.model","product.extract.model","product.interpret.model"))try(var f=new Fixture(op)){
    f.bound(()->{try(var admission=f.admission()){f.consume(f.observed(f.raw,admission));}});
    require(f.seen.size()==1&&f.seen.get(0).agent()==null&&f.meter.samples.get(0).call.agent()==null,"no fabricated Agent");
    require(f.seen.get(0).modelExecutionId().equals(f.meter.samples.get(0).call.modelExecutionId()),"same actual owner model id");
   }
  });
  test("one-admission-one-execution-no-reuse",()->{try(var f=new Fixture("bank.transfer.understanding.model")){f.bound(()->{var a=f.admission();f.consume(f.observed(f.raw,a));f.consume(f.observed(f.raw,a));a.close();});require(f.streams.get()==2&&f.seen.size()==1,"second body preserved but no second admission");}});
  test("missing-admission-preserves-result-no-witness",()->{try(var f=new Fixture("bank.transfer.understanding.model")){f.bound(()->f.consume(f.observed(f.raw,null)));require(f.streams.get()==1&&f.seen.isEmpty(),"not silently Agent fallback");}});
  test("closed-before-dispatch",()->{try(var f=new Fixture("bank.transfer.understanding.model")){f.bound(()->{var a=f.admission();a.close();f.consume(f.observed(f.raw,a));});require(f.seen.isEmpty()&&f.streams.get()==1,"closed omission only");}});
  test("closed-after-dispatch-late-first-chunk",()->{try(var f=new Fixture("bank.transfer.understanding.model")){f.bound(()->{var a=f.admission();var it=f.observed(f.raw,a).stream(MESSAGES,OPTIONS);a.close();while(it.hasNext())it.next();((AutoCloseable)it).close();});require(f.seen.isEmpty(),"late chunk never writes witness");}});
  test("live-lease-expired-after-dispatch",()->{try(var f=new Fixture("bank.transfer.understanding.model")){f.bound(()->{var a=f.admission();var it=f.observed(f.raw,a).stream(MESSAGES,OPTIONS);f.live.set(false);while(it.hasNext())it.next();});require(f.seen.isEmpty(),"bank lease ends");}});
  test("cross-turn-not-reusable",()->{try(var f=new Fixture("bank.transfer.understanding.model")){f.bound(()->{var a=f.admission();var other=new TrustedExecution.P05RequestContext(f.p.sessionId(),UUID.randomUUID().toString(),UUID.randomUUID().toString(),f.p.traceId());try(var p=TrustedExecution.bindP05Request(other)){f.consume(f.observed(f.raw,a));}a.close();});require(f.seen.isEmpty(),"wrong turn");}});
  test("invalid-first-dispatch-still-spends-admission",()->{try(var f=new Fixture("bank.transfer.understanding.model")){f.bound(()->{var a=f.admission();var wrong=new TrustedExecution.P05RequestContext(f.p.sessionId(),UUID.randomUUID().toString(),UUID.randomUUID().toString(),f.p.traceId());try(var p=TrustedExecution.bindP05Request(wrong)){f.consume(f.observed(f.raw,a));}f.consume(f.observed(f.raw,a));a.close();});require(f.streams.get()==2&&f.seen.isEmpty(),"failed first call cannot lend admission to a second call");}});
  test("wrong-model-span-live-first-dispatch-spends-token",()->{
   for(String invalid:List.of("model","span","live"))try(var f=new Fixture("bank.transfer.understanding.model")){
    f.bound(()->{var a=f.admission();
     if(invalid.equals("model"))f.consume(f.observed(f.newRaw(),a));
     else if(invalid.equals("span")){var other=f.provider.get("fixture").spanBuilder("bank.transfer.understanding.model").startSpan();try(var scope=other.makeCurrent()){f.consume(f.observed(f.raw,a));}finally{other.end();}}
     else {f.live.set(false);f.consume(f.observed(f.raw,a));f.live.set(true);}
     f.consume(f.observed(f.raw,a));a.close();});require(f.seen.isEmpty()&&f.streams.get()==2,"invalid first "+invalid+" dispatch spent token");
   }
  });
  test("concurrent-real-dispatch-hook-single-witness",()->{try(var f=new Fixture("bank.transfer.understanding.model")){
   f.bound(()->{var a=f.admission();var barrier=new CountDownLatch(2);var workers=Executors.newFixedThreadPool(2);try{var futures=new ArrayList<Future<?>>();for(int i=0;i<2;i++)futures.add(workers.submit(()->{try{f.bound(()->{barrier.countDown();require(barrier.await(2,TimeUnit.SECONDS),"both actual dispatch callers entered");f.consume(f.observed(f.raw,a));});}catch(Exception e){throw new RuntimeException(e);}}));for(var future:futures)future.get(3,TimeUnit.SECONDS);}finally{workers.shutdownNow();a.close();}});
   require(f.streams.get()==2&&f.seen.size()==1&&f.meter.samples.size()==2,"one admission winner, both business replies");
   require(f.meter.samples.stream().anyMatch(sample->sample.call.modelExecutionId().equals(f.seen.get(0).modelExecutionId())),"witness has the actual winning owner id");
  }});
  test("no-dispatch-does-not-consume-or-invent-owner",()->{try(var f=new Fixture("bank.transfer.understanding.model")){
   f.bound(()->{var a=f.admission();f.dispatch.set(false);f.consume(f.observed(f.raw,a));require(f.meter.samples.isEmpty()&&f.seen.isEmpty(),"no dispatch no native owner");f.dispatch.set(true);f.consume(f.observed(f.raw,a));a.close();});require(f.meter.samples.size()==1&&f.seen.size()==1,"first real hook can use admission");
  }});
  test("different-raw-object-not-reusable",()->{try(var f=new Fixture("bank.transfer.understanding.model")){f.bound(()->{var a=f.admission();f.consume(f.observed(f.newRaw(),a));a.close();});require(f.seen.isEmpty(),"same model name is not same call object");}});
  test("different-current-model-span-not-reusable",()->{try(var f=new Fixture("bank.transfer.understanding.model")){f.bound(()->{var a=f.admission();var other=f.provider.get("fixture").spanBuilder("bank.transfer.understanding.model").startSpan();try(var s=other.makeCurrent()){f.consume(f.observed(f.raw,a));}finally{other.end();}a.close();});require(f.seen.isEmpty(),"different span");}});
  test("alias-or-root-span-cannot-mint",()->{
   try(var f=new Fixture("root")){f.bound(()->require(WorkflowCallAdmission.admit(f.raw,f.span,WorkflowCallAdmission.Role.TRANSFER,f.p,f.live::get).isEmpty(),"root denied"));}
   try(var f=new Fixture("bank.transfer.understanding.model")){f.bound(()->{try(var alias=Span.wrap(f.span.getSpanContext()).makeCurrent()){require(WorkflowCallAdmission.admit(f.raw,f.span,WorkflowCallAdmission.Role.TRANSFER,f.p,f.live::get).isEmpty(),"valid SC alias denied");}});}
  });
  test("no-p05-cannot-mint",()->{try(var f=new Fixture("bank.transfer.understanding.model")){try(var s=f.span.makeCurrent()){require(WorkflowCallAdmission.admit(f.raw,f.span,WorkflowCallAdmission.Role.TRANSFER,f.p,f.live::get).isEmpty(),"no trusted current p05");}}});
  test("nonnull-agent-never-falls-to-workflow",()->{try(var f=new Fixture("bank.transfer.understanding.model")){f.bound(()->{var wrong=new TrustedExecution.AgentExecutionIdentity("foreign","id","wrong-s","wrong-t");try(var a=TrustedExecution.bindAgent(wrong)){require(WorkflowCallAdmission.admit(f.raw,f.span,WorkflowCallAdmission.Role.TRANSFER,f.p,f.live::get).isEmpty(),"no admission when Agent exists");f.consume(NativeModelMeterObservation.actualProvider(f.raw,f.meter,f.seen::add));}});require(f.seen.isEmpty(),"conflicting old Agent mode still denies");}});
  test("matched-agent-stays-original-mode",()->{try(var f=new Fixture("bank.transfer.understanding.model")){f.bound(()->{var agent=new TrustedExecution.AgentExecutionIdentity("actual","actual-id",f.p.sessionId(),f.p.turnId());try(var a=TrustedExecution.bindAgent(agent)){require(WorkflowCallAdmission.admit(f.raw,f.span,WorkflowCallAdmission.Role.TRANSFER,f.p,f.live::get).isEmpty(),"matching Agent not new mode");f.consume(NativeModelMeterObservation.actualProvider(f.raw,f.meter,f.seen::add));}});require(f.seen.size()==1&&f.seen.get(0).agent()!=null,"old Agent evidence retained");}});
  test("explicit-workflow-never-falls-back-to-matched-agent",()->{try(var f=new Fixture("bank.transfer.understanding.model")){f.bound(()->{var agent=new TrustedExecution.AgentExecutionIdentity("actual","id",f.p.sessionId(),f.p.turnId());try(var a=TrustedExecution.bindAgent(agent)){f.consume(f.observed(f.raw,null));}});require(f.seen.isEmpty()&&f.streams.get()==1,"bad Workflow mode stays witness-absent while body runs");}});
  test("agent-arrives-after-admission-denies-no-fallback",()->{try(var f=new Fixture("bank.transfer.understanding.model")){f.bound(()->{var a=f.admission();try(var wrong=TrustedExecution.bindAgent(new TrustedExecution.AgentExecutionIdentity("foreign","id","s","t"))){f.consume(f.observed(f.raw,a));}a.close();});require(f.seen.isEmpty(),"no wrong Agent downgrade");}});
  test("actual-async-adapter-context-and-off-behavior",()->{try(var f=new Fixture("bank.transfer.understanding.model");var engine=new ProviderStreamMessageModel.Engine()){
   f.bound(()->{var a=f.admission();var on=new Properties();on.setProperty("bank.provider-stream-message.enabled","true");var model=ProviderStreamMessageModel.configuredWorkflow(f.raw,f.meter,on,engine,new ProviderStreamMessageModel.Limits(Duration.ofSeconds(1),20,1000),a,f.seen::add);var result=model.invoke(MESSAGES,OPTIONS).toCompletableFuture();require(result.get(2,TimeUnit.SECONDS).getContentAsString().equals("firstlater"),"whole response");((ProviderStreamMessageModel.StreamResult)result).physicalCleanup().toCompletableFuture().get(1,TimeUnit.SECONDS);a.close();
    var off=ProviderStreamMessageModel.configuredWorkflow(f.raw,f.meter,new Properties(),engine,new ProviderStreamMessageModel.Limits(Duration.ofSeconds(1),20,1000),null,f.seen::add);require(off.invoke(MESSAGES,OPTIONS).toCompletableFuture().get().getContentAsString().equals("original sync"),"off original invoke");});
   require(f.seen.size()==1&&f.invokes.get()==1&&f.streams.get()==1,"one stream, one explicitly separate off unit call");
  }});
  System.out.println("WORKFLOW_RESULT "+new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(Map.of("gates",results,"httpRequests",0,"source","native producer API with unit-only dispatch/memory iterator")));
 }
}
