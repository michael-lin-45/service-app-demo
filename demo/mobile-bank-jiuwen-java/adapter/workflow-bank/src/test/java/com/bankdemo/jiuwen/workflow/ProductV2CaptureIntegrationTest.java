package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.*;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.context.Context;
import io.opentelemetry.api.GlobalOpenTelemetry;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class ProductV2CaptureIntegrationTest {
 @TempDir Path temp;
 @Test void actualV2TransformHitReachesSdkOutbox() throws Exception { run("HIT","519066",true); }
 @Test void actualV2EmptyDoesNotCreateReceipt() throws Exception { run("EMPTY","519066",false); }
 @Test void actualV2WrongReferenceDoesNotCreateReceipt() throws Exception { run("HIT","OTHER",false); }
 @Test void actualV2SlowCoreHttpKeepsVerifiedResultWithinBudget() throws Exception { run("HIT","519066",true,true); }
 private void run(String outcome,String code,boolean available) throws Exception {
  run(outcome,code,available,false);
 }
 private void run(String outcome,String code,boolean available,boolean slowModel) throws Exception {
  List<com.fasterxml.jackson.databind.JsonNode> events=new ArrayList<>();
  var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
  SessionEventTransport transport=(id,producer,body)->{
   try{events.add(mapper.readTree(body));}catch(Exception e){throw new IllegalStateException(e);}
   return new SessionEventTransport.DeliveryReceipt(SessionEventTransport.Disposition.ACCEPTED,id,null);
  };
  var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
  var httpWorkers=java.util.concurrent.Executors.newCachedThreadPool();server.setExecutor(httpWorkers);
  var slow=new java.util.concurrent.atomic.AtomicBoolean();var modelCalls=new java.util.concurrent.atomic.AtomicInteger();
  server.createContext("/v1/chat/completions",exchange->{
   modelCalls.incrementAndGet();exchange.getRequestBody().readAllBytes();
   try{if(slow.get())Thread.sleep(1000);byte[] bytes="{\"id\":\"fixture\",\"model\":\"loopback\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"回环\"},\"finish_reason\":\"stop\"}]}".getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);}catch(Exception ignored){}finally{exchange.close();}
  });
  server.createContext("/internal/bank/product-knowledge",exchange->{
   exchange.getRequestBody().readAllBytes();
   byte[] bytes=("{\"productName\":\"汇添富蓝筹稳健混合\",\"retrievalOutcome\":\""+outcome+"\",\"businessOutcome\":\""+outcome+"\",\"knowledgeVersion\":\"test-kb\",\"evidenceSource\":\"RAG_KNOWLEDGE_BASE\",\"references\":[{\"documentId\":\"product:519066\",\"productCode\":\""+code+"\",\"sourceVersion\":\"test-v1\"}],\"evidenceText\":\"仅私有回环验证产品依据\"}").getBytes(StandardCharsets.UTF_8);
   exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
  });server.start();
  try(var outbox=new SessionEventOutbox(temp.resolve("events.db"),WorkflowBankApplication.PRODUCER,transport,Clock.systemUTC(),Duration.ZERO,Duration.ZERO);
      var pipeline=new WorkflowBankPipeline(temp.resolve("graph.db"),new GraphPublisher((path,body)->GraphReplies.reply(path,body,200),WorkflowBankApplication.SYSTEM_KEY,WorkflowBankApplication.PRODUCER),WorkflowBankSessions::newSession)) {
   Model model;
   if(slowModel){
    var env=new org.springframework.mock.env.MockEnvironment().withProperty("models.wealth-interpret.base-url","http://127.0.0.1:"+server.getAddress().getPort()).withProperty("models.wealth-interpret.api-key","test-only-key").withProperty("models.wealth-interpret.model","loopback");
    model=WorkflowModelFactory.productRole(env,"wealth-interpret","http://unused","unused","unused",java.util.function.UnaryOperator.identity()).get();
    model.invoke(List.of(new com.openjiuwen.core.foundation.llm.schema.UserMessage("local warmup"))).toCompletableFuture().get();slow.set(true);
   }else{model=mock(Model.class);when(model.invoke(any(List.class))).thenReturn(CompletableFuture.completedFuture(AssistantMessage.builder().content("私有回环解释").build()));}
   var interpreter=new ProductInterpretationModel(()->model,()->model,GlobalOpenTelemetry.getTracer("v2-capture-test"),java.time.Duration.ofSeconds(35),slowModel?java.time.Duration.ofMillis(300):java.time.Duration.ofSeconds(30));
   var knowledge=SharedProductKnowledgeClient.configured("http://127.0.0.1:"+server.getAddress().getPort()+"/internal/bank/product-knowledge","test-only-token-000000000000");
   var compiler=new WorkflowPlanCompiler(name->{throw new AssertionError("No business tool permitted");},BankWorkflowPlans::require,null,knowledge,interpreter);
   var plan=ProductInterpretationL2Workflow.plan();
   assertThat(plan.version()).isEqualTo("2.0.0");
   assertThat(plan.nodes().stream().filter(n->n.id().equals("select_product")).findFirst().orElseThrow().kind()).isEqualTo(WorkflowPlan.Kind.TRANSFORM);
   var inputs=Map.<String,Object>of("product","519066","query","基金519066怎么样？");
   var baseline=compiler.compileObserved(plan,WorkflowRunScope.minimal("baseline"),new EdgeTransferRegistry(),new ArrayList<>(),new ArrayList<>(),WorkflowBankSessions.newSession());
   Object expected=baseline.execute(inputs,baseline.planHash()).getResult();
   var input=WorkflowInputBoundary.open(WorkflowBankChatController.inputFactory(false,true,outbox),WorkflowBankApplication.SYSTEM_KEY,WorkflowBankApplication.PRODUCER,"v2-test-session","基金519066怎么样？",Context.root(),null,true);
   long started=System.nanoTime();var result=pipeline.handle(compiler,plan,inputs,input.request());
   if(slowModel){long elapsed=java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);assertThat(elapsed).isLessThan(2000);assertThat(String.valueOf(result.output().getResult())).contains("补充解读暂不可用","product:519066");assertThat(modelCalls.get()).isEqualTo(3);System.out.println("REAL_CORE_SLOW_GRAPH elapsedMs="+elapsed+" supplement=UNAVAILABLE receipt=AVAILABLE physicalModelAttempts=2+1warmup");}
   assertThat(result.output().getState()).isEqualTo(com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED);
   assertThat(result.output().getResult()).isEqualTo(expected);
   var projection=input.request().transferResultCapture().projection();
   assertThat(projection.state()).isEqualTo(available?"AVAILABLE":"WAITING_SOURCE");
   assertThat(projection.operations()).hasSize(available?1:0);
   input.settleDurably(WorkflowInputBoundary.completed("v2-test-session","私有回环结束"));
   assertThat(outbox.retryPending(true,10)).isEqualTo(1);
   assertThat(events).hasSize(1);
   var safe=events.get(0).path("safe_projection");
   assertThat(safe.path("business_result_state").asText()).isEqualTo(available?"AVAILABLE":"WAITING_SOURCE");
   if(available){
    var op=safe.path("business_result").path("operations").get(0);
    assertThat(op.path("receipt_kind").asText()).isEqualTo("DEMO_PRODUCT_EXPLANATION_RESULT_V1");
    assertThat(op.path("tool_call_id").asText()).isEqualTo("workflow:"+input.request().inputTurnId()+":select_product");
    assertThat(op.path("receipt").size()).isEqualTo(3);
    assertThat(op.path("receipt").path("product_code").asText()).isEqualTo("519066");
    assertThat(op.path("receipt").path("document_id").asText()).isEqualTo("product:519066");
    assertThat(op.path("receipt").path("source_version").asText()).isEqualTo("test-v1");
   }
  }finally{server.stop(0);httpWorkers.shutdownNow();}
 }
}
