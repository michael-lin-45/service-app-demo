package com.bankdemo.jiuwen.workflow;
import com.bankdemo.jiuwen.result.meter.*;
import com.openjiuwen.core.foundation.llm.*;
import com.openjiuwen.core.foundation.llm.schema.*;
import com.openjiuwen.core.foundation.llm.modelclients.ProviderDispatchFixture;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
/** No HTTP: actual Core graph, in-memory provider iterator with explicitly unit-only dispatch fixture. */
class WorkflowGraphAgentContextTest {
 @TempDir Path temp;
 @Test void actualPregelWorkerKeepsAdmittedAgentAndModelNineKeys()throws Exception{graph(true);}
 @Test void originalAgentModeWithoutAgentDoesNotInventWitness()throws Exception{graph(false);}
 void graph(boolean withAgent)throws Exception{
  var exporter=InMemorySpanExporter.create();try(var provider=SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();var nativeMeter=TtftMeterFixture.create();var legacyEngine=new ProviderStreamMessageModel.Engine();var owner=new WorkflowGenAiOwner(nativeMeter,true)){
   var tracer=ObservedGraphTracer.forProvider(provider);var root=provider.get("fixture").spanBuilder("root").startSpan();
   String sid="graph-agent-fixture",turn=UUID.randomUUID().toString();var p05=new TrustedExecution.P05RequestContext(sid,turn,UUID.randomUUID().toString(),root.getSpanContext().getTraceId());
   var actual=new TrustedExecution.AgentExecutionIdentity("controlled-real-agent-scope",UUID.randomUUID().toString(),sid,turn);
   var request=new WorkflowRequestContext("bank","owner",sid,turn,Context.root().with(root));
   Model.ModelClient client=new Model.ModelClient(){public CompletionStage<AssistantMessage> invoke(List<BaseMessage> m,ModelInvokeOptions o){throw new AssertionError("No sync fallback");}
    public Iterator<AssistantMessageChunk> stream(List<BaseMessage> m,ModelInvokeOptions o){ProviderDispatchFixture.dispatch("graph-fixture");return List.of(AssistantMessageChunk.builder().content("{\"intent\":\"TRANSFER\",\"recipient\":null,\"amount\":null,\"amountPresent\":false,\"question\":\"fixture question\"}").build()).iterator();}};
   var model=new Model(client,ModelClientConfig.builder().clientProvider("openai").apiBase("http://unused").apiKey("fixture").maxRetries(0).build(),ModelRequestConfig.builder().modelName("graph-fixture").build());
   var props=new Properties();props.setProperty("bank.provider-stream-message.enabled","true");
   var observed=withAgent?owner.observe(model):ProviderStreamMessageModel.configured(model,nativeMeter.recorder(),props,legacyEngine,new ProviderStreamMessageModel.Limits(java.time.Duration.ofSeconds(2),100,10000),value->{});var caller=Thread.currentThread();
   var tool=new LocalFunction(ToolCard.builder().id("fixture_understand").name("fixture_understand").description("controlled unit").inputParams(Map.of("type","object")).build(),args->{
    assertNotSame(caller,Thread.currentThread());assertEquals(p05,TrustedExecution.currentP05Request());
    if(withAgent)assertEquals(actual,TrustedExecution.currentAgent());else assertTrue(TrustedExecution.currentAgent()==null||TrustedExecution.currentAgent().executionId()==null);
    try{var result=new TransferModelUnderstanding(()->observed,tracer,request).understand("fixture","NONE");return Map.of("question",result.question());}catch(Exception e){throw new RuntimeException(e);}
   });
   var plan=WorkflowPlan.builder().graphId("bank.agent.context.fixture.v1").node(WorkflowPlan.node("start",WorkflowPlan.Kind.START))
      .node(WorkflowPlan.toolNode("understand","fixture_understand")).node(WorkflowPlan.endNode("end",Map.of("result","${understand}"))).edge("start","understand").edge("understand","end").build();
   try(var p=TrustedExecution.bindP05Request(p05);AutoCloseable a=withAgent?TrustedExecution.bindAgent(actual):()->{};
       var pipeline=new WorkflowBankPipeline(temp.resolve(withAgent?"bound.db":"absent.db"),new GraphPublisher((path,body)->GraphReplies.reply(path,body,200),"bank","owner"),WorkflowBankSessions::newSession,tracer)){
    var result=pipeline.handle(new WorkflowPlanCompiler(name->tool),plan,Map.of(),request);assertEquals(com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED,result.output().getState());
   }finally{root.end();}
   var data=exporter.getFinishedSpanItems().stream().filter(s->s.getName().equals("bank.transfer.understanding.model")).findFirst().orElseThrow();
   var count=data.getAttributes().asMap().keySet().stream().filter(k->k.getKey().startsWith("bank.model.")).count();assertEquals(withAgent?9:0,count);
   assertEquals(1,owner.modelObservations().size());var measured=owner.modelObservations().get(0);assertEquals(p05,measured.call().p05Request());
   if(withAgent)assertEquals(measured.call().modelExecutionId(),data.getAttributes().get(AttributeKey.stringKey("bank.model.execution_id")));
   else assertNull(measured.call().agent());
  }
 }
 @Test void nestedAndForeignWorkersRestoreAgentAndMaskAbsentCapture()throws Exception{
  try(var provider=SdkTracerProvider.builder().build();var tracer=ObservedGraphTracer.forProvider(provider)){
   var root=provider.get("fixture").spanBuilder("root").startSpan();var p05=new TrustedExecution.P05RequestContext("s",UUID.randomUUID().toString(),UUID.randomUUID().toString(),root.getSpanContext().getTraceId());
   var request=new WorkflowRequestContext("bank","owner","s",p05.turnId(),Context.root().with(root));var scope=new WorkflowRunScope("run-fixture",null,"bank","owner","s",p05.turnId(),p05.traceId());
   var defs=Map.of(scope.runId(),new WorkflowPlanCompiler.RunDefinition(ProductInterpretationL2Workflow.plan(),scope,null));
   var admitted=new TrustedExecution.AgentExecutionIdentity("admitted","actual-agent-id","s",p05.turnId());
   ObservedGraphTracer.ExecutionTrace bound,absent;
   try(var p=TrustedExecution.bindP05Request(p05);var a=TrustedExecution.bindAgent(admitted)){bound=tracer.executionTrace(request,defs);}
   try(var p=TrustedExecution.bindP05Request(p05)){absent=tracer.executionTrace(request,defs);}
   var worker=Executors.newSingleThreadExecutor();try{worker.submit(()->{
    var foreign=new TrustedExecution.AgentExecutionIdentity("foreign","foreign-id","foreign-s","foreign-t");
    try(var old=TrustedExecution.bindAgent(foreign)){
     try(var outer=bound.start(scope,"start","outer")){
      assertEquals(admitted,TrustedExecution.currentAgent());
      assertThrows(CancellationException.class,()->{try(var inner=absent.start(scope,"start","inner")){assertNull(TrustedExecution.currentAgent().executionId());throw new CancellationException("fixture");}});
      assertEquals(admitted,TrustedExecution.currentAgent());
     }assertEquals(foreign,TrustedExecution.currentAgent());
    }catch(Exception e){throw new RuntimeException(e);}assertNull(TrustedExecution.currentAgent());
   }).get(5,TimeUnit.SECONDS);assertNull(worker.submit(TrustedExecution::currentAgent).get());}finally{worker.shutdownNow();root.end();}
  }
 }
}
