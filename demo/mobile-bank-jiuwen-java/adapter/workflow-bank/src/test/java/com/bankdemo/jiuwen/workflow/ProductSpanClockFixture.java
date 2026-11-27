package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.*;
import com.openjiuwen.core.foundation.llm.*;
import com.openjiuwen.core.foundation.llm.schema.*;
import com.openjiuwen.core.foundation.llm.modelclients.ProviderDispatchFixture;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.common.Clock;
import io.opentelemetry.sdk.trace.*;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Private component diagnostic. Actual bank/Core/SDK; memory knowledge/model, HTTP=0. */
final class ProductSpanClockFixture {
 static final com.fasterxml.jackson.databind.ObjectMapper JSON=new com.fasterxml.jackson.databind.ObjectMapper();
 static final class StepClock implements Clock {
  final AtomicLong ticks=new AtomicLong(1_000_000_000L); final AtomicLong offset=new AtomicLong();
  public long now(){return 1_800_000_000_000_000_000L+ticks.get()+offset.get();}
  public long nanoTime(){return ticks.getAndAdd(100_000L);}
 }
 static final class Capture implements SpanProcessor {
  final List<SpanData> ended=new CopyOnWriteArrayList<>();final List<Map<String,Object>> events=new CopyOnWriteArrayList<>();
  final Map<String,ReadWriteSpan> live=new ConcurrentHashMap<>();final AtomicLong seq=new AtomicLong();final StepClock clock;
  Capture(StepClock clock){this.clock=clock;}
  static Object anchor(Span s){try{var f=s.getClass().getDeclaredField("clock");f.setAccessible(true);return f.get(s);}catch(Exception e){return null;}}
  public void onStart(Context parent,ReadWriteSpan s){
   var p=Span.fromContext(parent);var actual=live.get(p.getSpanContext().getSpanId());var e=new LinkedHashMap<String,Object>();
   e.put("sequence",seq.incrementAndGet());e.put("event","START");e.put("spanId",s.getSpanContext().getSpanId());e.put("name",s.getName());e.put("thread",Thread.currentThread().getName());e.put("parentContextClass",p.getClass().getName());e.put("parentSpanId",p.getSpanContext().getSpanId());
   e.put("actualParentRecordingAtChildStart",actual!=null&&actual.isRecording());
   e.put("sameAnchoredClockObjectAsActualParent",actual!=null&&anchor(actual)==anchor(s));events.add(e);live.put(s.getSpanContext().getSpanId(),s);
   if(clock!=null&&s.getName().equals("graph.node.interpret_product"))clock.offset.set(10_000_000L);
  }
  public void onEnd(ReadableSpan s){ended.add(s.toSpanData());events.add(Map.of("sequence",seq.incrementAndGet(),"event","END","spanId",s.getSpanContext().getSpanId(),"name",s.getName(),"thread",Thread.currentThread().getName(),"atMonotonicNanos",System.nanoTime()));if(clock!=null&&s.getName().equals("product.interpret.model"))clock.offset.set(0);}
  public boolean isStartRequired(){return true;}public boolean isEndRequired(){return true;}
 }
 static Model raw(String model,String answer,String mode){
  var client=new Model.ModelClient(){
   public CompletionStage<AssistantMessage> invoke(List<BaseMessage> m,ModelInvokeOptions o){throw new AssertionError("No sync fallback");}
   public Iterator<AssistantMessageChunk> stream(List<BaseMessage> m,ModelInvokeOptions o){ProviderDispatchFixture.dispatch(model);
    if(mode.equals("throw"))throw new IllegalStateException("CONTROLLED_STREAM_FAILURE");
    class Chunks implements Iterator<AssistantMessageChunk>,AutoCloseable {
     boolean consumed;volatile boolean closed;
     public boolean hasNext(){return !consumed&&!closed;}
     public AssistantMessageChunk next(){if(mode.equals("delayed")||mode.equals("budget")){try{Thread.sleep(mode.equals("budget")?500:30);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException("CONTROLLED_INTERRUPTED",e);}}consumed=true;return AssistantMessageChunk.builder().content(answer).build();}
     public void close(){closed=true;}
    }return new Chunks();
   }
  };
  return new Model(client,ModelClientConfig.builder().clientProvider("openai").apiBase("http://unused").apiKey("fixture").maxRetries(0).build(),ModelRequestConfig.builder().modelName(model).build());
 }
 static Map<String,Object> run(Path dir,String mode,boolean nested,boolean stepped)throws Exception{
  Files.createDirectories(dir);var clock=stepped?new StepClock():null;var capture=new Capture(clock);var builder=SdkTracerProvider.builder().addSpanProcessor(capture);if(clock!=null)builder.setClock(clock);
  try(var provider=builder.build();var owner=new WorkflowGenAiOwner(TtftMeterFixture.create(),true)){
   var tracer=ObservedGraphTracer.forProvider(provider);var root=tracer.inputSpan("component-"+mode);String tid=UUID.randomUUID().toString();
   var p05=new TrustedExecution.P05RequestContext("component-"+mode,tid,UUID.randomUUID().toString(),root.getSpanContext().getTraceId());
   var request=new WorkflowRequestContext("bank","owner",p05.sessionId(),tid,OwnedSpanContexts.with(Context.root(),root));
   var extraction=owner.observe(raw("memory-extract","{\"productName\":\"519066\"}","normal"));var model=owner.observe(raw("memory-explain","controlled component explanation",mode));
   var product=new ProductInterpretationModel(()->extraction,()->model,tracer.modelTracer(),Duration.ofSeconds(2),mode.equals("budget")?Duration.ofMillis(20):Duration.ofSeconds(2));
   var knowledge=mock(SharedProductKnowledgeClient.class);when(knowledge.lookup(anyString(),anyString())).thenReturn(new SharedProductKnowledgeClient.Knowledge("controlled product","HIT","HIT","component-kb","RAG_KNOWLEDGE_BASE",List.of(new SharedProductKnowledgeClient.Reference("product:519066","519066","component-v1")),"component-only verified evidence",null));
   var plan=ProductInterpretationL2Workflow.plan();
   if(nested)plan=WorkflowPlan.builder().graphId("bank.component.outer.v1").node(WorkflowPlan.node("start",WorkflowPlan.Kind.START).withInputs(Map.of("query","${query}","product","${product}"))).node(WorkflowPlan.subWorkflowNode("child",BankWorkflowPlans.PRODUCT).withInputs(Map.of("query","${start.query}","product","${start.product}"))).node(WorkflowPlan.endNode("end",Map.of("result","${child}"))).edge("start","child").edge("child","end").build();
   var compiler=new WorkflowPlanCompiler(name->{throw new AssertionError("Unexpected real business tool");},id->ProductInterpretationL2Workflow.plan(),null,knowledge,product);
   String state;
   try(var bound=TrustedExecution.bindP05Request(p05);var pipeline=new WorkflowBankPipeline(dir.resolve("component-journal.db"),new GraphPublisher((path,bytes)->GraphReplies.reply(path,bytes,200),"bank","owner"),WorkflowBankSessions::newSession,tracer)){
    state=pipeline.handle(compiler,plan,Map.of("query","controlled question","product",""),request).output().getState().toString();
   }finally{root.end();}
   var spans=new ArrayList<Map<String,Object>>();var pairs=new ArrayList<Map<String,Object>>();var byId=new HashMap<String,SpanData>();for(var s:capture.ended)byId.put(s.getSpanId(),s);
   for(var s:capture.ended){var attrs=new LinkedHashMap<String,Object>();s.getAttributes().forEach((k,v)->{if(k.getKey().startsWith("bank.model.")||k.getKey().startsWith("graph."))attrs.put(k.getKey(),v);});spans.add(Map.of("name",s.getName(),"spanId",s.getSpanId(),"traceId",s.getTraceId(),"parentSpanId",s.getParentSpanId(),"startEpochNanos",Long.toString(s.getStartEpochNanos()),"endEpochNanos",Long.toString(s.getEndEpochNanos()),"scope",s.getInstrumentationScopeInfo().getName(),"status",s.getStatus().getStatusCode().toString(),"attributes",attrs));
    var p=byId.get(s.getParentSpanId());if(p!=null){long cs=s.getStartEpochNanos()/1_000_000,ce=s.getEndEpochNanos()/1_000_000,ps=p.getStartEpochNanos()/1_000_000,pe=p.getEndEpochNanos()/1_000_000;
     pairs.add(Map.of("child",s.getName(),"childId",s.getSpanId(),"parent",p.getName(),"parentId",p.getSpanId(),"startDeltaNanos",s.getStartEpochNanos()-p.getStartEpochNanos(),"endDeltaNanos",p.getEndEpochNanos()-s.getEndEpochNanos(),"outsideParentMillis",cs<ps||ce>pe,"sameTrace",s.getTraceId().equals(p.getTraceId())));
    }
   }
   var result=new LinkedHashMap<String,Object>();result.put("mode",mode);result.put("nested",nested);result.put("injectedClockStep",stepped);result.put("scope","Actual bank Core product graph, unit-only model dispatch/knowledge; not historical eaf replay");result.put("http",0);result.put("workflowState",state);result.put("spans",spans);result.put("parentPairs",pairs);result.put("callbackOrder",capture.events);result.put("strictContainmentParser","ns / 1_000_000; child.startMs < parent.startMs || child.endMs > parent.endMs");
   Files.writeString(dir.resolve("span-data.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsString(result));return result;
  }
 }
}
