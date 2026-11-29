package com.bankdemo.jiuwen.workflow;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.*;
import com.bankdemo.jiuwen.result.meter.*;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class ProductModelBudgetTest {
 @Test void slowRealCoreHttpInvokeIsBoundedWithoutRetryAndWithoutUsage() throws Exception {
  var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
  var pool=Executors.newCachedThreadPool();server.setExecutor(pool);
  var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var ended=new CountDownLatch(1);
  var attempts=new AtomicInteger();var active=new AtomicInteger();var slow=new AtomicBoolean();
  server.createContext("/v1/chat/completions",ex->{
   attempts.incrementAndGet();active.incrementAndGet();if(slow.get())entered.countDown();
   try{ex.getRequestBody().readAllBytes();if(slow.get())release.await(5,TimeUnit.SECONDS);byte[] b="{\"id\":\"fixture\",\"model\":\"role-model\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}".getBytes();ex.sendResponseHeaders(200,b.length);ex.getResponseBody().write(b);}catch(Exception ignored){}finally{active.decrementAndGet();if(slow.get())ended.countDown();ex.close();}
  });server.start();
  var meter=mock(NativeExecutionMeter.class);var measurement=mock(NativeExecutionMeter.LlmMeasurement.class);
  when(meter.beginLlm(any())).thenReturn(measurement);
  try {
   var env=new org.springframework.mock.env.MockEnvironment().withProperty("models.wealth-interpret.base-url","http://127.0.0.1:"+server.getAddress().getPort()).withProperty("models.wealth-interpret.api-key","test-only-key").withProperty("models.wealth-interpret.model","role-model");
   Model raw=WorkflowModelFactory.productRole(env,"wealth-interpret","http://unused","unused","fallback",java.util.function.UnaryOperator.identity()).get();
   raw.invoke(List.of(new UserMessage("local warmup"))).toCompletableFuture().get(3,TimeUnit.SECONDS);
   int before=attempts.get();slow.set(true);
   Model model=NativeModelMeterObservation.actualProvider(raw,meter);
   long start=System.nanoTime();
   assertThrows(TimeoutException.class,()->ProductModelCall.invoke(model,List.of(new UserMessage("slow fixture")),Duration.ofMillis(1500)));
   long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
   assertTrue(elapsed<3000,"bounded caller elapsed="+elapsed);assertTrue(entered.await(1,TimeUnit.SECONDS));
   Thread.sleep(300);assertEquals(1,attempts.get()-before);
   release.countDown();assertTrue(ended.await(3,TimeUnit.SECONDS));assertEquals(0,active.get());
   var completion=org.mockito.ArgumentCaptor.forClass(TrustedExecution.TrustedLlmCompletion.class);
   verify(measurement,timeout(2000).times(1)).finish(completion.capture());
   assertEquals("CANCELLED",completion.getValue().outcome());verify(measurement,never()).providerUsage(any());
   System.out.println("SLOW_HTTP_RECEIPT elapsedMs="+elapsed+" attempts="+(attempts.get()-before)+" handlerActiveAfterRelease="+active.get()+" physicalCancelAck=NOT_OBSERVABLE_AT_SERVER");
  }finally{release.countDown();server.stop(0);pool.shutdownNow();}
 }
 @Test void sameP05AndOtelArePropagatedAndRestoredAcrossSuccessAndFailure() throws Exception {
  try(var provider=SdkTracerProvider.builder().build()){
   Span root=provider.get("test").spanBuilder("root").startSpan();
   var p=new TrustedExecution.P05RequestContext("session",UUID.randomUUID().toString(),UUID.randomUUID().toString(),root.getSpanContext().getTraceId());
   Model model=mock(Model.class);var response=AssistantMessage.builder().content("ok").build();
   when(model.invoke(any(List.class))).thenAnswer(i->{assertEquals(p,TrustedExecution.currentP05Request());assertEquals(root.getSpanContext(),Span.current().getSpanContext());return CompletableFuture.completedFuture(response);});
   try(var scope=root.makeCurrent();var binding=TrustedExecution.bindP05Request(p)) {
    assertSame(response,ProductModelCall.invoke(model,List.of(new UserMessage("fixture")),Duration.ofSeconds(2)));assertSame(p,TrustedExecution.currentP05Request());
   }finally{root.end();}
   assertNull(TrustedExecution.currentP05Request());
   var original=new IllegalStateException("original");
   when(model.invoke(any(List.class))).thenAnswer(i->{var actual=TrustedExecution.currentP05Request();assertTrue(actual==null||actual.requestId()==null);throw original;});
   assertSame(original,assertThrows(IllegalStateException.class,()->ProductModelCall.invoke(model,List.of(new UserMessage("fixture")),Duration.ofSeconds(2))));
  }
 }
 @Test void callerCancellationInterruptsWorkerAndDoesNotLeakIntoNextTurn() throws Exception {
  Model model=mock(Model.class);var entered=new CountDownLatch(1);var stopped=new CountDownLatch(1);
  when(model.invoke(any(List.class))).thenAnswer(i->{entered.countDown();try{Thread.sleep(5000);return CompletableFuture.completedFuture(null);}finally{stopped.countDown();}});
  var owner=Executors.newSingleThreadExecutor();
  try{var pending=owner.submit(()->{try{return ProductModelCall.invoke(model,List.of(new UserMessage("fixture")),Duration.ofSeconds(3));}catch(Exception e){throw new RuntimeException(e);}});
   assertTrue(entered.await(1,TimeUnit.SECONDS));pending.cancel(true);assertTrue(stopped.await(2,TimeUnit.SECONDS));
  }finally{owner.shutdownNow();}
 }
 @Test void workerAndQueueAreBoundedAndReleasedAfterSaturation() throws Exception {
  var field=ProductModelCall.class.getDeclaredField("CALLS");field.setAccessible(true);var pool=(ThreadPoolExecutor)field.get(null);
  assertEquals(8,pool.getMaximumPoolSize());assertEquals(0,pool.getQueue().remainingCapacity());
  var entered=new CountDownLatch(8);var release=new CountDownLatch(1);Model model=mock(Model.class);
  when(model.invoke(any(List.class))).thenAnswer(i->{entered.countDown();release.await(3,TimeUnit.SECONDS);return CompletableFuture.completedFuture(AssistantMessage.builder().content("ok").build());});
  var callers=Executors.newFixedThreadPool(8);var futures=new ArrayList<Future<?>>();
  try{for(int i=0;i<8;i++)futures.add(callers.submit(()->{try{ProductModelCall.invoke(model,List.of(new UserMessage("fixture")),Duration.ofSeconds(4));}catch(Exception e){throw new RuntimeException(e);}}));
   assertTrue(entered.await(2,TimeUnit.SECONDS));assertEquals(8,pool.getActiveCount());
   assertThrows(RejectedExecutionException.class,()->ProductModelCall.invoke(model,List.of(new UserMessage("fixture")),Duration.ofSeconds(1)));
   release.countDown();for(var f:futures)f.get(2,TimeUnit.SECONDS);
  }finally{release.countDown();callers.shutdownNow();}
  long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);while(pool.getActiveCount()!=0&&System.nanoTime()<until)Thread.sleep(10);
  assertEquals(0,pool.getActiveCount());assertEquals(0,pool.getQueue().size());
  System.out.println("WORKER_RECEIPT max=8 observedActive=8 rejectedNinth=true finalActive=0 queue=0");
 }
 @Test void onlyProductV2GetsFiniteNinetySecondGraphBudget() {
  var compiler=new WorkflowPlanCompiler(BankWorkflowTools::resolve);
  var product=WorkflowBankSessions.newSession();
  compiler.compileObserved(ProductInterpretationL2Workflow.plan(),WorkflowRunScope.minimal("product-budget"),new EdgeTransferRegistry(),new ArrayList<>(),new ArrayList<>(),product);
  assertEquals(90.0,product.config().getEnv("_execute_timeout"));
  var balance=WorkflowBankSessions.newSession();var original=balance.config().getEnv("_execute_timeout");
  compiler.compileObserved(BankWorkflowPlans.require(BankWorkflowPlans.BALANCE),WorkflowRunScope.minimal("balance-budget"),new EdgeTransferRegistry(),new ArrayList<>(),new ArrayList<>(),balance);
  assertEquals(original,balance.config().getEnv("_execute_timeout"));
 }
 @Test void productEntryPointsUseTheirOwnRoleAndExplicitThinkingInRealHttpRequests() throws Exception {
  var requests=new java.util.concurrent.CopyOnWriteArrayList<com.fasterxml.jackson.databind.JsonNode>();var json=new com.fasterxml.jackson.databind.ObjectMapper();
  var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
  server.createContext("/v1/chat/completions",ex->{var request=json.readTree(ex.getRequestBody());requests.add(request);String content=request.path("model").asText().equals("param-extract-model")?"{\"productName\":\"519066\"}":"仅解释角色输出";byte[] b=json.writeValueAsBytes(Map.of("id","fixture","choices",List.of(Map.of("index",0,"message",Map.of("role","assistant","content",content),"finish_reason","stop"))));ex.getResponseHeaders().set("Content-Type","application/json");ex.sendResponseHeaders(200,b.length);ex.getResponseBody().write(b);ex.close();});server.start();
  try{var env=new org.springframework.mock.env.MockEnvironment();
   for(String role:List.of("param-extract","wealth-interpret")){env.withProperty("models."+role+".base-url","http://127.0.0.1:"+server.getAddress().getPort()+"/v1").withProperty("models."+role+".api-key","test-only-key").withProperty("models."+role+".model",role+"-model");}
   env.withProperty("models.thinking.roles.param-extract","false").withProperty("models.thinking.roles.wealth-interpret","true");
   var extract=WorkflowModelFactory.productRole(env,"param-extract","http://unused","unused","fallback",java.util.function.UnaryOperator.identity());
   var explain=WorkflowModelFactory.productRole(env,"wealth-interpret","http://unused","unused","fallback",java.util.function.UnaryOperator.identity());
   var product=new ProductInterpretationModel(extract,explain,io.opentelemetry.api.GlobalOpenTelemetry.getTracer("real-entry-test"));
   assertEquals("519066",product.parameters("基金519066怎么样？","").get("product"));
   var verified=Map.<String,Object>of("errCode",0,"data",Map.of("status","COMPLETED","message","真实测试入口资料","ragEvidence",Map.of("documentId","product:519066")));
   var data=(Map<?,?>)product.explain(verified,"基金519066怎么样？").get("data");assertEquals("MODEL",data.get("interpretationSource"));assertEquals("COMPLETED",data.get("interpretationStatus"));assertTrue(String.valueOf(data.get("message")).contains("仅解释角色输出"));
   assertEquals(2,requests.size());assertEquals("param-extract-model",requests.get(0).path("model").asText());assertEquals("wealth-interpret-model",requests.get(1).path("model").asText());
   assertTrue(requests.get(0).path("enable_thinking").isBoolean());assertFalse(requests.get(0).path("enable_thinking").asBoolean());assertTrue(requests.get(1).path("enable_thinking").asBoolean());
   assertTrue(requests.get(0).path("messages").toString().contains("productName"));assertTrue(requests.get(1).path("messages").toString().contains("真实测试入口资料"));
  }finally{server.stop(0);}
 }
}
