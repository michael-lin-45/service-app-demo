package com.bankdemo.jiuwen.workflow;
import com.bankdemo.jiuwen.result.meter.*;
import com.openjiuwen.core.foundation.llm.*;
import com.openjiuwen.core.foundation.llm.schema.*;
import com.openjiuwen.core.foundation.llm.modelclients.ProviderDispatchFixture;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
/** No HTTP; invokes the production routing model caller and compares its actual owner execution. */
class WorkflowRoutingAdmissionTest {
 @Test void routingModelWithoutSdkAgentUsesBoundWorkflowSource()throws Exception{
  var exporter=InMemorySpanExporter.create();try(var provider=SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();var owner=new WorkflowGenAiOwner(TtftMeterFixture.create(),true)){
   Model.ModelClient client=new Model.ModelClient(){
    public CompletionStage<AssistantMessage> invoke(List<BaseMessage> m,ModelInvokeOptions o){throw new AssertionError("no fallback");}
    public Iterator<AssistantMessageChunk> stream(List<BaseMessage> m,ModelInvokeOptions o){ProviderDispatchFixture.dispatch("routing-fixture");return List.of(AssistantMessageChunk.builder().content("{\"domain\":\"BANK\"}").build()).iterator();}
   };
   var raw=new Model(client,ModelClientConfig.builder().clientProvider("openai").apiBase("http://unused").apiKey("fixture").maxRetries(0).build(),ModelRequestConfig.builder().modelName("routing-fixture").build());
   var router=new BankLayeredIntentRouter(()->owner.observe(raw),provider.get("fixture"),Map.of("BANK",Set.of("bank")),Map.of("BANK",Set.of("TRANSFER")));
   var method=BankLayeredIntentRouter.class.getDeclaredMethod("invokeAttempt",List.class,String.class,int.class,String.class,long.class);method.setAccessible(true);
   var root=provider.get("fixture").spanBuilder("root").startSpan();var p=new TrustedExecution.P05RequestContext("route-fixture",UUID.randomUUID().toString(),UUID.randomUUID().toString(),root.getSpanContext().getTraceId());
   try(var scope=root.makeCurrent();var request=TrustedExecution.bindP05Request(p)){
    assertNull(TrustedExecution.currentAgent());var json=(com.fasterxml.jackson.databind.JsonNode)method.invoke(router,List.of(new UserMessage("fixture")),"L0",1,null,System.nanoTime()+TimeUnit.SECONDS.toNanos(2));assertEquals("BANK",json.path("domain").asText());
   }finally{root.end();}
   var span=exporter.getFinishedSpanItems().stream().filter(s->s.getName().equals("layered-routing.model")).findFirst().orElseThrow();
   assertEquals(9,span.getAttributes().asMap().keySet().stream().filter(k->k.getKey().startsWith("bank.model.")).count());
   var actual=owner.modelObservations().get(0);assertNull(actual.call().agent());assertEquals(p,actual.call().p05Request());assertEquals(actual.call().modelExecutionId(),span.getAttributes().get(AttributeKey.stringKey("bank.model.execution_id")));
   assertEquals(actual.firstOutputNanos()-actual.startedAtNanos(),span.getAttributes().get(AttributeKey.longKey("bank.model.time_to_first_output_ns")));
  }
 }
}
