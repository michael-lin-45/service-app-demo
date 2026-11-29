package com.bankdemo.jiuwen.workflow;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.*;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
class ProductClockCaptureTest {
 @TempDir Path temp;
 @Test void actualProductGraphRetainsReceiptThroughSdkOutboxWithoutHttp()throws Exception{
  var events=new ArrayList<com.fasterxml.jackson.databind.JsonNode>();var json=new com.fasterxml.jackson.databind.ObjectMapper();
  SessionEventTransport transport=(id,producer,body)->{try{events.add(json.readTree(body));}catch(Exception e){throw new IllegalStateException(e);}return new SessionEventTransport.DeliveryReceipt(SessionEventTransport.Disposition.ACCEPTED,id,null);};
  try(var provider=SdkTracerProvider.builder().build();var outbox=new SessionEventOutbox(temp.resolve("events.db"),WorkflowBankApplication.PRODUCER,transport,Clock.systemUTC(),Duration.ZERO,Duration.ZERO)){
   var tracer=ObservedGraphTracer.forProvider(provider);var root=tracer.inputSpan("clock-capture");
   var model=mock(Model.class);when(model.invoke(any(List.class))).thenReturn(CompletableFuture.completedFuture(AssistantMessage.builder().content("memory explanation").build()));
   var product=new ProductInterpretationModel(()->model,tracer.modelTracer());var knowledge=mock(SharedProductKnowledgeClient.class);
   when(knowledge.lookup(anyString(),anyString())).thenReturn(new SharedProductKnowledgeClient.Knowledge("controlled product","HIT","HIT","component-kb","RAG_KNOWLEDGE_BASE",List.of(new SharedProductKnowledgeClient.Reference("product:519066","519066","component-v1")),"memory verified evidence",null));
   var input=WorkflowInputBoundary.open(WorkflowBankChatController.inputFactory(false,true,outbox),WorkflowBankApplication.SYSTEM_KEY,WorkflowBankApplication.PRODUCER,"clock-capture","fixture",OwnedSpanContexts.with(Context.root(),root),null,true);
   var compiler=new WorkflowPlanCompiler(name->{throw new AssertionError("Unexpected real tool");},BankWorkflowPlans::require,null,knowledge,product);
   try(var pipeline=new WorkflowBankPipeline(temp.resolve("graph.db"),new GraphPublisher((path,body)->GraphReplies.reply(path,body,200),WorkflowBankApplication.SYSTEM_KEY,WorkflowBankApplication.PRODUCER),WorkflowBankSessions::newSession,tracer)){
    assertEquals(com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED,pipeline.handle(compiler,ProductInterpretationL2Workflow.plan(),Map.of("product","519066","query","fixture"),input.request()).output().getState());
    assertEquals("AVAILABLE",input.request().transferResultCapture().projection().state());input.settleDurably(WorkflowInputBoundary.completed("clock-capture","fixture completed"));assertEquals(1,outbox.retryPending(true,10));assertEquals(1,events.size());
    assertEquals("519066",events.get(0).path("safe_projection").path("business_result").path("operations").path(0).path("receipt").path("product_code").asText());
   }finally{root.end();}
  }
 }
}
