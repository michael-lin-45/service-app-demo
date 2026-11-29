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
import io.opentelemetry.context.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
/** Production wealth/product callers on real Core graph workers, no SDK Agent and no HTTP. */
class WorkflowIndependentL2AdmissionTest {
 @TempDir Path temp;
 Model raw(String model,String answer){
  Model.ModelClient c=new Model.ModelClient(){public CompletionStage<AssistantMessage> invoke(List<BaseMessage> m,ModelInvokeOptions o){throw new AssertionError("no fallback");}
   public Iterator<AssistantMessageChunk> stream(List<BaseMessage> m,ModelInvokeOptions o){ProviderDispatchFixture.dispatch(model);return List.of(AssistantMessageChunk.builder().content(answer).build()).iterator();}};
  return new Model(c,ModelClientConfig.builder().clientProvider("openai").apiBase("http://unused").apiKey("fixture").maxRetries(0).build(),ModelRequestConfig.builder().modelName(model).build());
 }
 @Test void wealthUnderstandingAndProductRolesKeepNineKeysWithoutSdkAgent()throws Exception{
  var exporter=InMemorySpanExporter.create();try(var provider=SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();var owner=new WorkflowGenAiOwner(TtftMeterFixture.create(),true)){
   var tracer=ObservedGraphTracer.forProvider(provider);var root=provider.get("fixture").spanBuilder("root").startSpan();String sid="independent-l2-fixture",turn=UUID.randomUUID().toString();
   var p=new TrustedExecution.P05RequestContext(sid,turn,UUID.randomUUID().toString(),root.getSpanContext().getTraceId());var request=new WorkflowRequestContext("bank","owner",sid,turn,Context.root().with(root));
   var wealth=owner.observe(raw("wealth-fixture","{\"risk\":\"稳健\",\"productType\":\"基金\",\"focusArea\":null,\"question\":null}"));
   var extract=owner.observe(raw("extract-fixture","{\"productName\":\"519066\"}"));var explain=owner.observe(raw("explain-fixture","controlled product explanation"));
   var body=new LocalFunction(ToolCard.builder().id("fixture_independent").name("fixture_independent").description("memory-only model callers").inputParams(Map.of("type","object")).build(),args->{
    assertNull(TrustedExecution.currentAgent());assertEquals(p,TrustedExecution.currentP05Request());
    try{
     assertEquals("基金",new WealthModelUnderstanding(()->wealth,tracer,request).understand("fixture").productType());
     var product=new ProductInterpretationModel(()->extract,()->explain,provider.get("fixture"));assertEquals("519066",product.parameters("fixture","").get("product"));
     var input=Map.<String,Object>of("errCode",0,"data",Map.of("status","COMPLETED","message","controlled verified fixture","ragEvidence",Map.of("documentId","fixture-only")));
     var output=product.explain(input,"fixture");assertEquals("MODEL",((Map<?,?>)output.get("data")).get("interpretationSource"));return Map.of("status","fixture-complete");
    }catch(Exception e){throw new RuntimeException(e);}
   });
   var plan=WorkflowPlan.builder().graphId("bank.independent.fixture.v1").node(WorkflowPlan.node("start",WorkflowPlan.Kind.START)).node(WorkflowPlan.toolNode("call","fixture_independent")).node(WorkflowPlan.endNode("end",Map.of("result","${call}"))).edge("start","call").edge("call","end").build();
   try(var bound=TrustedExecution.bindP05Request(p);var pipeline=new WorkflowBankPipeline(temp.resolve("graph.db"),new GraphPublisher((path,bytes)->GraphReplies.reply(path,bytes,200),"bank","owner"),WorkflowBankSessions::newSession,tracer)){
    assertNull(TrustedExecution.currentAgent());assertEquals(com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED,pipeline.handle(new WorkflowPlanCompiler(name->body),plan,Map.of(),request).output().getState());
   }finally{root.end();}
   var observations=owner.modelObservations();assertEquals(3,observations.size());
   for(var call:observations){assertNull(call.call().agent());assertEquals(p,call.call().p05Request());var span=exporter.getFinishedSpanItems().stream().filter(s->call.call().modelExecutionId().equals(s.getAttributes().get(AttributeKey.stringKey("bank.model.execution_id")))).findFirst().orElseThrow();assertEquals(9,span.getAttributes().asMap().keySet().stream().filter(k->k.getKey().startsWith("bank.model.")).count());assertEquals(call.firstOutputNanos()-call.startedAtNanos(),span.getAttributes().get(AttributeKey.longKey("bank.model.time_to_first_output_ns")));}
  }
 }
}
