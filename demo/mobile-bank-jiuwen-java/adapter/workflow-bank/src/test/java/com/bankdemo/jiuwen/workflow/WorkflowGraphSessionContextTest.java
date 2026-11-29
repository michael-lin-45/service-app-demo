package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowGraphSessionContextTest {
 @TempDir Path temp;
 @Test void actualCoreGraphAndNativeHttpArmsRetainAllThreeModelIdentities() throws Exception { threeCalls(false); }
 @Test void missingL2UsageRemainsUnknownEvenWhenOtherTwoModelsHaveUsage() throws Exception { threeCalls(true); }
 record Captured(ObservedGraphTracer.ExecutionTrace trace,WorkflowRunScope scope,TrustedExecution.P05RequestContext expected,Span root){}
 Captured capture(ObservedGraphTracer tracer,SdkTracerProvider provider,String session,boolean absent,boolean mismatch) throws Exception {
  var root=provider.get("context-test").spanBuilder("root").startSpan();
  var p=new TrustedExecution.P05RequestContext(session,UUID.randomUUID().toString(),UUID.randomUUID().toString(),root.getSpanContext().getTraceId());
  var request=new WorkflowRequestContext("bank","owner",session,p.turnId(),Context.root().with(root));
  var scope=new WorkflowRunScope("wfrun-"+UUID.randomUUID(),null,"bank","owner",session,p.turnId(),p.traceId());
  var runs=Map.of(scope.runId(),new WorkflowPlanCompiler.RunDefinition(ProductInterpretationL2Workflow.plan(),scope,null));
  if(absent)return new Captured(tracer.executionTrace(request,runs),scope,p,root);
  var upstream=mismatch?new TrustedExecution.P05RequestContext("different-session",p.turnId(),p.requestId(),p.traceId()):p;
  try(var bound=TrustedExecution.bindP05Request(upstream)){return new Captured(tracer.executionTrace(request,runs),scope,p,root);}
 }
 @Test void nestedNodesAndCancellationRestoreThePreviouslyBoundWorkerContext() throws Exception {
  try(var provider=SdkTracerProvider.builder().build();var tracer=ObservedGraphTracer.forProvider(provider)){
   var a=capture(tracer,provider,"session-a",false,false);var b=capture(tracer,provider,"session-b",false,false);var worker=Executors.newSingleThreadExecutor();
   try{
    worker.submit(()->{
     var foreign=new TrustedExecution.P05RequestContext("foreign","old-turn","old-request","old-trace");
     try(var old=TrustedExecution.bindP05Request(foreign)){
      try(var outer=a.trace().start(a.scope(),"start","outer")){
       assertEquals(a.expected(),TrustedExecution.currentP05Request());var original=new CancellationException("controlled cancellation");
       var actual=assertThrows(CancellationException.class,()->{try(var inner=b.trace().start(b.scope(),"start","inner")){assertEquals(b.expected(),TrustedExecution.currentP05Request());throw original;}});
       assertSame(original,actual);assertEquals(a.expected(),TrustedExecution.currentP05Request());
      }
      assertSame(foreign,TrustedExecution.currentP05Request());
     }catch(Exception e){throw new RuntimeException(e);}
     assertNull(TrustedExecution.currentP05Request());
    }).get(5,TimeUnit.SECONDS);
    assertNull(worker.submit(TrustedExecution::currentP05Request).get(5,TimeUnit.SECONDS));
   }finally{worker.shutdownNow();a.root().end();b.root().end();}
  }
 }
 @Test void simultaneousDifferentSessionsRemainIsolatedOnActualWorkerThreads() throws Exception {
  try(var provider=SdkTracerProvider.builder().build();var tracer=ObservedGraphTracer.forProvider(provider)){
   var a=capture(tracer,provider,"parallel-a",false,false);var b=capture(tracer,provider,"parallel-b",false,false);var workers=Executors.newFixedThreadPool(2);var entered=new CountDownLatch(2);
   try{
    var futures=new ArrayList<Future<?>>();
    for(var c:List.of(a,b))futures.add(workers.submit(()->{try(var node=c.trace().start(c.scope(),"start",UUID.randomUUID().toString())){entered.countDown();assertTrue(entered.await(3,TimeUnit.SECONDS));assertEquals(c.expected(),TrustedExecution.currentP05Request());}catch(Exception e){throw new RuntimeException(e);}assertNull(TrustedExecution.currentP05Request());}));
    for(var future:futures)future.get(5,TimeUnit.SECONDS);
   }finally{workers.shutdownNow();a.root().end();b.root().end();}
  }
 }
 @Test void absentUpstreamNeverBorrowsAnUnrelatedWorkerTurn() throws Exception { invalidUpstream(true); }
 @Test void mismatchedUpstreamNeverBorrowsAnUnrelatedWorkerTurn() throws Exception { invalidUpstream(false); }
 void invalidUpstream(boolean absent) throws Exception {
  try(var provider=SdkTracerProvider.builder().build();var tracer=ObservedGraphTracer.forProvider(provider)){
   var c=capture(tracer,provider,"target",absent,!absent);var foreign=new TrustedExecution.P05RequestContext("foreign","old-turn","old-request","old-trace");
   try(var old=TrustedExecution.bindP05Request(foreign)){
    try(var node=c.trace().start(c.scope(),"start","controlled")){var current=TrustedExecution.currentP05Request();assertTrue(current==null||current.requestId()==null);assertNotEquals(foreign,current);}
    assertSame(foreign,TrustedExecution.currentP05Request());
   }finally{c.root().end();}
  }
 }
 @Test void mismatchedGraphScopeSuppressesCapturedIdentityAndPreservesOriginalException() throws Exception {
  try(var provider=SdkTracerProvider.builder().build();var tracer=ObservedGraphTracer.forProvider(provider)){
   var c=capture(tracer,provider,"target",false,false);var wrong=new WorkflowRunScope(c.scope().runId(),null,"bank","owner","wrong-session",c.scope().inputTurnId(),c.scope().traceId());
   var original=new IllegalStateException("controlled node failure");
   try{var actual=assertThrows(IllegalStateException.class,()->{try(var node=c.trace().start(wrong,"start","controlled")){assertNull(TrustedExecution.currentP05Request());throw original;}});assertSame(original,actual);assertNull(TrustedExecution.currentP05Request());}finally{c.root().end();}
  }
 }
 void threeCalls(boolean missing) throws Exception {
  var count=new AtomicInteger();var mapper=new ObjectMapper();
  var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
  server.createContext("/v1/chat/completions",exchange->{
   exchange.getRequestBody().readAllBytes();int n=count.incrementAndGet();
   String content=n==2?"{\"productName\":\"519066\"}":"controlled local model reply";
   var body=new LinkedHashMap<String,Object>();body.put("id","local-"+n);body.put("model","local-model");
   body.put("choices",List.of(Map.of("index",0,"finish_reason","stop","message",Map.of("role","assistant","content",content))));
   body.put("usage",missing&&n==2?Map.of("prompt_tokens",n*10):Map.of("prompt_tokens",n*10,"completion_tokens",n+1,"total_tokens",n*10+n+1));
   byte[] bytes=mapper.writeValueAsBytes(body);exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
  });
  server.createContext("/internal/bank/product-knowledge",exchange->{
   byte[] bytes=mapper.writeValueAsBytes(Map.of("productName","汇添富蓝筹稳健混合","retrievalOutcome","HIT","businessOutcome","HIT","knowledgeVersion","controlled-test","evidenceSource","RAG_KNOWLEDGE_BASE","references",List.of(Map.of("documentId","product:519066","productCode","519066","sourceVersion","controlled-test")),"evidenceText","Controlled loopback fixture; not real RAG evidence"));
   exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
  });server.start();
  try(var provider=SdkTracerProvider.builder().build();var tracer=ObservedGraphTracer.forProvider(provider)){
   var root=provider.get("fixture").spanBuilder("root").startSpan();
   var p05=new TrustedExecution.P05RequestContext("graph-source",UUID.randomUUID().toString(),UUID.randomUUID().toString(),root.getSpanContext().getTraceId());
   var calls=new CopyOnWriteArrayList<TrustedExecution.TrustedLlmCall>();
   var delegate=mock(NativeExecutionMeter.class);when(delegate.beginLlm(any())).thenAnswer(i->{calls.add(i.getArgument(0));return mock(NativeExecutionMeter.LlmMeasurement.class);});
   var source=new WorkflowSessionObservationSource(delegate);
   try(var turn=source.open(WorkflowSessionObservationSource.Key.of(p05));var bound=TrustedExecution.bindP05Request(p05);
       var pipeline=new WorkflowBankPipeline(temp.resolve("journal.db"),new GraphPublisher((path,body)->GraphReplies.reply(path,body,200),"bank","owner"),WorkflowBankSessions::newSession,tracer)){
    String endpoint="http://127.0.0.1:"+server.getAddress().getPort();
    var models=WorkflowModelFactory.configured(endpoint+"/v1","local-test-key","local-model",false,m->NativeModelMeterObservation.actualProvider(m,source));
    models.get().invoke(List.of(new UserMessage("controlled router request"))).toCompletableFuture().get(5,TimeUnit.SECONDS);
    var compiler=new WorkflowPlanCompiler(name->{throw new AssertionError("No upstream business tool");},BankWorkflowPlans::require,null,SharedProductKnowledgeClient.configured(endpoint+"/internal/bank/product-knowledge","local-test-token-000000000000"),new ProductInterpretationModel(models,provider.get("fixture")));
    var result=pipeline.handle(compiler,ProductInterpretationL2Workflow.plan(),Map.of("query","controlled product question","product",""),new WorkflowRequestContext("bank","owner",p05.sessionId(),p05.turnId(),Context.root().with(root)));
    assertEquals(com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED,result.output().getState());
    assertEquals(3,count.get());assertEquals(3,calls.size());
    assertTrue(calls.stream().allMatch(c->p05.equals(c.p05Request())),"Every actual HTTP arm must carry original P05; observed="+calls.stream().map(TrustedExecution.TrustedLlmCall::p05Request).toList());
    assertEquals(3,calls.stream().map(TrustedExecution.TrustedLlmCall::modelExecutionId).distinct().count());
    var snapshot=turn.freeze();assertEquals(3,snapshot.startedModels());
    if(missing){assertFalse(snapshot.fields().containsKey("tokens"));assertEquals("UNQUALIFIED",snapshot.tokenState());}
    else{assertEquals(69,snapshot.fields().get("tokens"));assertEquals("AVAILABLE",snapshot.tokenState());}
   }finally{root.end();}
  }finally{server.stop(0);}
 }
}
