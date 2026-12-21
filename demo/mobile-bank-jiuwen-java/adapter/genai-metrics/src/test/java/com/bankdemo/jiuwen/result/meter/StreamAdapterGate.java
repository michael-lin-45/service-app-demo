package com.bankdemo.jiuwen.result.meter;

import com.openjiuwen.core.foundation.llm.*;
import com.openjiuwen.core.foundation.llm.schema.*;
import com.openjiuwen.core.foundation.llm.modelclients.ProviderDispatchFixture;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.Context;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

/** Standalone narrow gate. Exactly one real loopback HTTP stream; other models are explicitly unit fixtures. */
public final class StreamAdapterGate {
    static final List<String> passed=new ArrayList<>();
    static final List<BaseMessage> MESSAGES=List.of(new UserMessage("fixture only"));
    static final ModelInvokeOptions OPTIONS=ModelInvokeOptions.builder().temperature(.1f).topP(.8f).maxTokens(99)
            .timeout(2f).tools(List.of(Map.of("type","function","function",Map.of("name","fixture_tool"))))
            .extraFields(Map.of("enable_thinking",false)).build();
    static final ProviderStreamMessageModel.Limits LIMITS=new ProviderStreamMessageModel.Limits(Duration.ofSeconds(3),100,10000);
    static void require(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    static void gate(String name,Checked test)throws Exception{test.run();passed.add(name);System.out.println("GATE "+name+" OK");}
    interface Checked{void run()throws Exception;}
    static AssistantMessageChunk chunk(String text){return AssistantMessageChunk.builder().role("assistant").content(text).build();}
    static class Spy implements NativeExecutionMeter {
        final List<Sample> samples=new CopyOnWriteArrayList<>();
        public LlmMeasurement beginLlm(TrustedExecution.TrustedLlmCall call){var s=new Sample(call);samples.add(s);return s;}
        public void toolExecuted(TrustedExecution.TrustedToolExecution t){}public boolean exporting(){return true;}
    }
    static class Sample implements NativeExecutionMeter.LlmMeasurement {
        final TrustedExecution.TrustedLlmCall call;volatile long start,epoch;final List<Long> first=new CopyOnWriteArrayList<>();
        final List<TrustedExecution.TrustedProviderUsage> usage=new CopyOnWriteArrayList<>();
        final List<TrustedExecution.TrustedLlmCompletion> terminal=new CopyOnWriteArrayList<>();
        Sample(TrustedExecution.TrustedLlmCall call){this.call=call;}
        public void startedAt(long n){start=n;}public void providerStartedAt(long n,long e){start=n;epoch=e;}
        public void firstOutput(long n){first.add(n);}public void providerUsage(TrustedExecution.TrustedProviderUsage u){usage.add(u);}
        public void finish(TrustedExecution.TrustedLlmCompletion c){terminal.add(c);}
    }
    static class Chunks implements Iterator<AssistantMessageChunk>,AutoCloseable {
        final Iterator<AssistantMessageChunk> values;final AtomicInteger closes=new AtomicInteger();
        Chunks(List<AssistantMessageChunk> values){this.values=values.iterator();}
        public boolean hasNext(){return values.hasNext();}public AssistantMessageChunk next(){return values.next();}
        public void close(){closes.incrementAndGet();}
    }
    static class FixtureModel extends Model {
        final Supplier<Iterator<AssistantMessageChunk>> chunks;final AtomicInteger invokes=new AtomicInteger(),streams=new AtomicInteger();
        volatile List<BaseMessage> messages;volatile ModelInvokeOptions options;
        FixtureModel(Supplier<Iterator<AssistantMessageChunk>> chunks){super((Model.ModelClient)(m,o)->CompletableFuture.completedFuture(new AssistantMessage("unused")));this.chunks=chunks;}
        public CompletionStage<AssistantMessage> invoke(List<BaseMessage> m,ModelInvokeOptions o){invokes.incrementAndGet();messages=m;options=o;ProviderDispatchFixture.dispatch("unit-fixture");return CompletableFuture.completedFuture(new AssistantMessage("sync reply"));}
        public Iterator<AssistantMessageChunk> stream(List<BaseMessage> m,ModelInvokeOptions o){streams.incrementAndGet();messages=m;options=o;ProviderDispatchFixture.dispatch("unit-fixture");return chunks.get();}
    }
    static <T> T bound(String identity,Supplier<T> work){
        String trace="0123456789abcdef0123456789abcdef",span="0123456789abcdef";
        var sc=SpanContext.create(trace,span,TraceFlags.getSampled(),TraceState.getDefault());
        var request=new TrustedExecution.P05RequestContext("s"+identity,"t"+identity,"r"+identity,trace);
        var agent=new TrustedExecution.AgentExecutionIdentity("fixture-agent",UUID.randomUUID().toString(),request.sessionId(),request.turnId());
        try(var scope=Context.current().with(Span.wrap(sc)).makeCurrent();var p=TrustedExecution.bindP05Request(request);var a=TrustedExecution.bindAgent(agent)){return work.get();}
        catch(RuntimeException e){throw e;}catch(Exception e){throw new RuntimeException(e);}
    }
    static ProviderStreamMessageModel.StreamResult invoke(Model m){return (ProviderStreamMessageModel.StreamResult)m.invoke(MESSAGES,OPTIONS).toCompletableFuture();}
    static void cleanup(ProviderStreamMessageModel.StreamResult future)throws Exception{require(future.physicalCleanup().toCompletableFuture().get(2,TimeUnit.SECONDS).equals("PHYSICAL_CLOSE_COMPLETED"),"physical close ack");}
    static void await(BooleanSupplier done)throws Exception{long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);while(!done.getAsBoolean()&&System.nanoTime()<until)Thread.sleep(5);require(done.getAsBoolean(),"bounded wait");}
    static Model measured(FixtureModel raw,Spy meter,List<NativeModelMeterObservation.FirstOutput> witness){return NativeModelMeterObservation.actualProvider(raw,meter,witness::add);}

    public static void main(String[] args)throws Exception{
        if(args.length==1&&args[0].equals("loopback")){
            gate("real-core-single-loopback-cancel-close",StreamAdapterGate::realLoopback);
            System.out.println("RESULT "+new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(Map.of("status","LOOPBACK_GATE_COMPLETE","gates",passed,"realHttpRequests",realRequests.get(),"runtimeBankRequests",0)));return;
        }
        gate("default-off-and-sync-not-ttft",()->{
            var raw=new FixtureModel(()->new Chunks(List.of(chunk("wrong path"))));var meter=new Spy();
            try(var engine=new ProviderStreamMessageModel.Engine()){
                Model off=ProviderStreamMessageModel.configured(raw,meter,new Properties(),engine,LIMITS,x->{});
                require(off.invoke(MESSAGES,OPTIONS).toCompletableFuture().get().getContentAsString().equals("sync reply"),"original sync response");
                require(raw.invokes.get()==1&&raw.streams.get()==0,"default stays sync");
                require(meter.samples.size()==1&&meter.samples.get(0).first.isEmpty()&&meter.samples.get(0).terminal.size()==1,"sync no false TTFT, duration retained");
            }
        });
        gate("metadata-text-first-clock-once",()->{
            AtomicLong now=new AtomicLong();var meter=new Spy();var values=new Chunks(List.of(chunk(""),chunk("a"),chunk("b")));
            var raw=new FixtureModel(()->values);var observed=new NativeModelMeterObservation(raw,meter,now::get);
            now.set(0);var it=observed.stream(MESSAGES,OPTIONS);now.set(80);it.next();require(meter.samples.get(0).first.isEmpty(),"metadata not first");
            now.set(300);it.next();now.set(900);it.next();require(!it.hasNext(),"exhausted");((AutoCloseable)it).close();((AutoCloseable)it).close();
            require(meter.samples.get(0).first.equals(List.of(300L)),"first effective output at300 only");require(meter.samples.get(0).terminal.size()==1,"one settlement");require(values.closes.get()==1,"one close");
        });
        gate("fragmented-json-tools-native-usage-options",()->{
            var usage=UsageMetadata.builder().providerTokenUsage(new UsageMetadata.ProviderTokenUsage("DIRECT_PROVIDER_USAGE_V1","fixture-response","PRESENT",7L,"PRESENT",3L)).build();
            var a=chunk("{\"ok\":");a.setToolCalls(List.of(new ToolCall("tool-1","function","transfer","{\"amount\":",0)));
            var b=chunk("true}");b.setToolCalls(List.of(new ToolCall(null,"function",null,"500}",0)));
            var c=chunk("");c.setUsageMetadata(usage);c.setFinishReason("tool_calls");
            var values=new Chunks(List.of(a,b,c));var raw=new FixtureModel(()->values);var meter=new Spy();var witness=new CopyOnWriteArrayList<NativeModelMeterObservation.FirstOutput>();
            try(var engine=new ProviderStreamMessageModel.Engine()){
                var model=ProviderStreamMessageModel.consuming(measured(raw,meter,witness),engine,LIMITS);
                var f=bound("json",()->invoke(model));var full=f.get(2,TimeUnit.SECONDS);cleanup(f);
                require(full.getClass()==AssistantMessage.class&&full.getContentAsString().equals("{\"ok\":true}"),"whole JSON return");
                require(full.getToolCalls().size()==1&&full.getToolCalls().get(0).getArguments().equals("{\"amount\":500}"),"tool arguments merged");
                require(full.getUsageMetadata()==usage&&full.getFinishReason().equals("tool_calls"),"raw usage object and finish preserved");
                require(raw.options==OPTIONS&&raw.messages==MESSAGES&&raw.invokes.get()==0&&raw.streams.get()==1,"same options/messages single stream");
                require(witness.size()==1&&witness.get(0).firstOutputKind().equals("TEXT"),"one typed text witness");
                var s=meter.samples.get(0);var w=witness.get(0);require(s.first.equals(List.of(w.firstOutputMonotonicNanos()))&&s.call.modelExecutionId().equals(w.modelExecutionId()),"same owner/event");
                require(w.elapsedNanos()==w.firstOutputMonotonicNanos()-w.dispatchMonotonicNanos()&&w.firstOutputEpochNanos()==w.dispatchEpochNanos()+w.elapsedNanos(),"paired clocks");
                require(s.terminal.size()==1&&s.usage.get(0).inputTokens()==7,"usage and settle once");
            }
        });
        gate("tool-only-id-metadata-reasoning-excluded",()->{
            var id=chunk("");id.setToolCalls(List.of(new ToolCall("id","function",null,null,0)));id.setReasoningContent("reasoning only");
            var tool=chunk("");tool.setToolCalls(List.of(new ToolCall(null,"function","pay","{",0)));
            var more=chunk("later text");var meter=new Spy();var witness=new CopyOnWriteArrayList<NativeModelMeterObservation.FirstOutput>();
            var raw=new FixtureModel(()->new Chunks(List.of(id,tool,more)));
            bound("tool",()->{var it=measured(raw,meter,witness).stream(MESSAGES,OPTIONS);it.next();require(witness.isEmpty()&&meter.samples.get(0).first.isEmpty(),"id/reasoning ignored");it.next();require(witness.size()==1&&witness.get(0).firstOutputKind().equals("TOOL_CALL"),"tool same first event");it.next();it.hasNext();return null;});
            require(witness.size()==1&&meter.samples.get(0).first.size()==1,"later text not second TTFT");
        });
        gate("empty-stream-no-zero-no-fallback",()->{
            var raw=new FixtureModel(()->new Chunks(List.of()));var meter=new Spy();
            try(var engine=new ProviderStreamMessageModel.Engine()){
                var f=invoke(ProviderStreamMessageModel.consuming(measured(raw,meter,new ArrayList<>()),engine,LIMITS));
                try{f.get(2,TimeUnit.SECONDS);throw new AssertionError("empty must fail");}catch(ExecutionException expected){require(expected.getCause().getMessage().equals("STREAM_EMPTY_RESPONSE"),"empty reason");}
                cleanup(f);require(raw.invokes.get()==0&&raw.streams.get()==1&&meter.samples.get(0).first.isEmpty(),"no replacement invoke or zero");
            }
        });
        gate("missing-usage-preserved-no-estimate",()->{
            var raw=new FixtureModel(()->new Chunks(List.of(chunk("content"))));var meter=new Spy();
            try(var engine=new ProviderStreamMessageModel.Engine()){
                var f=invoke(ProviderStreamMessageModel.consuming(measured(raw,meter,new ArrayList<>()),engine,LIMITS));
                require(f.get(2,TimeUnit.SECONDS).getUsageMetadata()==null,"missing stays absent");cleanup(f);require(meter.samples.get(0).usage.isEmpty(),"no fake usage");
            }
        });
        gate("legacy-synchronous-invoke-one-adapter-entry",()->{
            var raw=new FixtureModel(()->new Chunks(List.of(chunk("legacy"))));var meter=new Spy();
            try(var engine=new ProviderStreamMessageModel.Engine()){
                var m=ProviderStreamMessageModel.consuming(measured(raw,meter,new ArrayList<>()),engine,LIMITS);
                var full=m.invoke(MESSAGES,OPTIONS.getTools(),.1f,.8f,99,null,null,null,2f,Map.of("same",true));
                require(full.getContentAsString().equals("legacy")&&raw.streams.get()==1&&raw.invokes.get()==0,"legacy delegates once");
                require(raw.options.getTools().equals(OPTIONS.getTools())&&raw.options.getExtraFields().equals(Map.of("same",true)),"legacy options preserved");
                await(()->engine.activeJobs()==0);
            }
        });
        gate("cross-thread-two-turns-and-no-leak",()->{
            var seen=new CopyOnWriteArrayList<String>();
            var raw=new FixtureModel(()->{seen.add(TrustedExecution.currentP05Request().turnId()+":"+TrustedExecution.currentAgent().inputTurnId()+":"+Span.current().getSpanContext().getTraceId());return new Chunks(List.of(chunk("x")));});
            var meter=new Spy();var witness=new CopyOnWriteArrayList<NativeModelMeterObservation.FirstOutput>();
            try(var engine=new ProviderStreamMessageModel.Engine()){
                var model=ProviderStreamMessageModel.consuming(measured(raw,meter,witness),engine,LIMITS);
                var first=bound("one",()->invoke(model));var second=bound("two",()->invoke(model));first.get();second.get();cleanup(first);cleanup(second);
                require(new HashSet<>(seen).equals(Set.of("tone:tone:0123456789abcdef0123456789abcdef","ttwo:ttwo:0123456789abcdef0123456789abcdef")),"isolated contexts");
                require(TrustedExecution.currentP05Request()==null&&TrustedExecution.currentAgent()==null,"caller contexts restored");
                var noSource=new FixtureModel(()->{require(TrustedExecution.currentP05Request()==null&&TrustedExecution.currentAgent()==null&&!Span.current().getSpanContext().isValid(),"worker scopes restored");return new Chunks(List.of(chunk("none")));});
                var f=invoke(ProviderStreamMessageModel.consuming(measured(noSource,meter,witness),engine,LIMITS));f.get();cleanup(f);require(witness.size()==2,"unknown identities no witness");
            }
        });
        gate("deadline-physically-closes-blocked-iterator",()->{
            var closed=new CountDownLatch(1);var entered=new CountDownLatch(1);
            class Blocked implements Iterator<AssistantMessageChunk>,AutoCloseable {
                public boolean hasNext(){entered.countDown();while(closed.getCount()>0)try{closed.await();}catch(InterruptedException ignored){}return false;}
                public AssistantMessageChunk next(){throw new NoSuchElementException();}public void close(){closed.countDown();}
            }
            var raw=new FixtureModel(Blocked::new);try(var engine=new ProviderStreamMessageModel.Engine()){
                var model=ProviderStreamMessageModel.consuming(raw,engine,new ProviderStreamMessageModel.Limits(Duration.ofMillis(120),10,100));
                var f=invoke(model);require(entered.await(1,TimeUnit.SECONDS),"blocked body entered");
                try{f.get(1,TimeUnit.SECONDS);throw new AssertionError("timeout required");}catch(ExecutionException expected){require(expected.getCause() instanceof TimeoutException,"timeout reason");}
                cleanup(f);await(()->engine.activeJobs()==0);require(closed.getCount()==0&&raw.streams.get()==1,"real close method unblocked consumption");
            }
        });
        gate("size-bound-closes-no-second-request",()->{
            var values=new Chunks(List.of(chunk("too large")));var raw=new FixtureModel(()->values);
            try(var engine=new ProviderStreamMessageModel.Engine()){
                var f=invoke(ProviderStreamMessageModel.consuming(raw,engine,new ProviderStreamMessageModel.Limits(Duration.ofSeconds(1),10,2)));
                try{f.get();throw new AssertionError("bound must fail");}catch(ExecutionException expected){require(expected.getCause().getMessage().equals("STREAM_CHARACTER_LIMIT"),"bound reason");}
                cleanup(f);require(values.closes.get()==1&&raw.streams.get()==1&&raw.invokes.get()==0,"bounded cleanup no fallback");
            }
        });
        gate("usage-only-reasoning-blank-no-first-output",()->{
            var metadata=chunk(" ");metadata.setReasoningContent("reasoning");
            var usage=chunk("");usage.setUsageMetadata(UsageMetadata.builder().providerTokenUsage(new UsageMetadata.ProviderTokenUsage("DIRECT_PROVIDER_USAGE_V1","usage-only","PRESENT",1L,"PRESENT",0L)).build());
            var meter=new Spy();var witness=new CopyOnWriteArrayList<NativeModelMeterObservation.FirstOutput>();
            var raw=new FixtureModel(()->new Chunks(List.of(metadata,usage)));
            bound("usage",()->{var it=measured(raw,meter,witness).stream(MESSAGES,OPTIONS);while(it.hasNext())it.next();return null;});
            require(witness.isEmpty()&&meter.samples.get(0).first.isEmpty()&&meter.samples.get(0).usage.size()==1,"no metadata/reasoning/usage false TTFT");
        });
        gate("mismatched-p05-trace-no-witness",()->{
            var meter=new Spy();var witness=new CopyOnWriteArrayList<NativeModelMeterObservation.FirstOutput>();var raw=new FixtureModel(()->new Chunks(List.of(chunk("text"))));
            bound("mismatch",()->{var wrong=new TrustedExecution.P05RequestContext("smismatch","tmismatch","rmismatch","ffffffffffffffffffffffffffffffff");
                try(var p=TrustedExecution.bindP05Request(wrong)){var it=measured(raw,meter,witness).stream(MESSAGES,OPTIONS);while(it.hasNext())it.next();return null;}
                catch(Exception e){throw new RuntimeException(e);}});
            require(witness.isEmpty()&&meter.samples.get(0).first.size()==1,"metric source not rewritten; mismatched projection absent");
        });
        gate("failed-after-first-settles-once",()->{
            class Broken extends Chunks{Broken(){super(List.of(chunk("first")));}public boolean hasNext(){if(!values.hasNext())throw new IllegalStateException("fixture-failure");return true;}}
            var values=new Broken();var meter=new Spy();var raw=new FixtureModel(()->values);
            try(var engine=new ProviderStreamMessageModel.Engine()){
                var f=invoke(ProviderStreamMessageModel.consuming(measured(raw,meter,new ArrayList<>()),engine,LIMITS));
                try{f.get();throw new AssertionError("failure expected");}catch(ExecutionException e){require(e.getCause().getMessage().equals("fixture-failure"),"original failure preserved");}
                cleanup(f);var s=meter.samples.get(0);require(s.first.size()==1&&s.terminal.size()==1&&s.terminal.get(0).outcome().equals(TrustedExecution.FAILED),"first retained, failure not replaced by close");
            }
        });
        gate("explicit-stream-not-double-wrapped",()->{
            var raw=new FixtureModel(()->new Chunks(List.of(chunk("direct"))));var meter=new Spy();try(var engine=new ProviderStreamMessageModel.Engine()){
                var model=ProviderStreamMessageModel.consuming(measured(raw,meter,new ArrayList<>()),engine,LIMITS);var it=model.stream(MESSAGES,OPTIONS);while(it.hasNext())it.next();((AutoCloseable)it).close();
                require(raw.streams.get()==1&&raw.invokes.get()==0&&meter.samples.size()==1&&meter.samples.get(0).terminal.size()==1,"one direct streaming owner");}
        });
        gate("output-parser-incompatibility-rejected-before-request",()->{
            var parser=new com.openjiuwen.core.foundation.llm.output_parsers.BaseOutputParser(){
                public CompletableFuture<Object> parse(Object input){return CompletableFuture.completedFuture(input);}
                public Iterator<Object> streamParse(Iterator<?> input){return Collections.emptyIterator();}};
            var raw=new FixtureModel(()->new Chunks(List.of(chunk("unused"))));try(var engine=new ProviderStreamMessageModel.Engine()){
                var model=ProviderStreamMessageModel.consuming(raw,engine,LIMITS);var f=model.invoke(MESSAGES,OPTIONS.toBuilder().outputParser(parser).build()).toCompletableFuture();
                try{f.get();throw new AssertionError("unsupported parser rejected");}catch(ExecutionException e){require(e.getCause().getMessage().equals("STREAM_OUTPUT_PARSER_REQUIRES_COMPATIBILITY_ADAPTER"),"explicit parser limitation");}
                require(raw.streams.get()==0&&raw.invokes.get()==0,"no fallback or request");}
        });
        gate("retry-policy-unknown-rejected-before-request",()->{
            var raw=new FixtureModel(()->new Chunks(List.of(chunk("unused"))));var props=new Properties();props.setProperty("bank.provider-stream-message.enabled","true");
            try(var engine=new ProviderStreamMessageModel.Engine()){
                try{ProviderStreamMessageModel.configured(raw,new Spy(),props,engine,LIMITS,x->{});throw new AssertionError("unknown retry config rejected");}
                catch(IllegalArgumentException e){require(e.getMessage().equals("STREAM_REQUIRES_EXPLICIT_ZERO_PROVIDER_RETRIES"),"retry guard");}
                require(raw.invokes.get()==0&&raw.streams.get()==0,"no request");}
        });
        gate("sdk-histogram-same-first-event-no-sync-increment",StreamAdapterGate::sdkMetrics);
        gate("late-acquisition-after-owner-close-still-closes-body",()->{
            var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var values=new Chunks(List.of(chunk("late")));
            var raw=new FixtureModel(()->{entered.countDown();while(release.getCount()>0)try{release.await();}catch(InterruptedException ignored){}return values;});
            var engine=new ProviderStreamMessageModel.Engine();var f=invoke(ProviderStreamMessageModel.consuming(raw,engine,LIMITS));
            require(entered.await(1,TimeUnit.SECONDS),"acquisition entered");engine.close();release.countDown();
            cleanup(f);await(()->engine.activeJobs()==0);require(f.isCancelled()&&values.closes.get()==1,"late body actually closed, no success inference from Future.cancel");
        });
        gate("role-wall-budget-not-legacy-header-timeout",()->{
            var raw=new FixtureModel(()->new Chunks(List.of(chunk("bounded role response"))){
                public AssistantMessageChunk next(){try{Thread.sleep(30);}catch(InterruptedException e){throw new RuntimeException(e);}return super.next();}});
            try(var engine=new ProviderStreamMessageModel.Engine()){
                var model=ProviderStreamMessageModel.consuming(raw,engine,new ProviderStreamMessageModel.Limits(Duration.ofMillis(300),10,100));
                var headerOptions=OPTIONS.toBuilder().timeout(.001f).build();var f=(ProviderStreamMessageModel.StreamResult)model.invoke(MESSAGES,headerOptions).toCompletableFuture();
                require(f.get(1,TimeUnit.SECONDS).getContentAsString().equals("bounded role response"),"role budget preserved");cleanup(f);require(raw.options==headerOptions,"header timeout passed untouched");}
        });
        gate("default-off-keeps-parser-options-and-invoke",()->{
            var parser=new com.openjiuwen.core.foundation.llm.output_parsers.BaseOutputParser(){
                public CompletableFuture<Object> parse(Object x){return CompletableFuture.completedFuture(x);}
                public Iterator<Object> streamParse(Iterator<?> x){return Collections.emptyIterator();}};
            var options=OPTIONS.toBuilder().outputParser(parser).build();var raw=new FixtureModel(()->new Chunks(List.of()));
            try(var engine=new ProviderStreamMessageModel.Engine()){
                var off=ProviderStreamMessageModel.configured(raw,new Spy(),new Properties(),engine,LIMITS,x->{});
                require(off.invoke(MESSAGES,options).toCompletableFuture().get().getContentAsString().equals("sync reply"),"default-off original invoke");
                require(raw.options==options&&raw.options.getOutputParser()==parser&&raw.messages==MESSAGES&&raw.invokes.get()==1&&raw.streams.get()==0,"all off options/parser instances pass through");}
        });
        if(!Boolean.getBoolean("gate.skipLoopback"))gate("real-core-single-loopback-cancel-close",StreamAdapterGate::realLoopback);
        System.out.println("RESULT "+new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(Map.of("status","NARROW_GATES_COMPLETE","gates",passed,"realHttpRequests",realRequests.get(),"runtimeBankRequests",0,"scope","private source and exact dependency Core loopback only")));
    }
    static final AtomicInteger realRequests=new AtomicInteger();
    static void sdkMetrics()throws Exception{
        var collected=new CopyOnWriteArrayList<io.opentelemetry.sdk.metrics.data.MetricData>();
        var exporter=new io.opentelemetry.sdk.metrics.export.MetricExporter(){
            public io.opentelemetry.sdk.metrics.data.AggregationTemporality getAggregationTemporality(io.opentelemetry.sdk.metrics.InstrumentType type){return io.opentelemetry.sdk.metrics.data.AggregationTemporality.CUMULATIVE;}
            public io.opentelemetry.sdk.common.CompletableResultCode export(Collection<io.opentelemetry.sdk.metrics.data.MetricData> values){collected.addAll(values);return io.opentelemetry.sdk.common.CompletableResultCode.ofSuccess();}
            public io.opentelemetry.sdk.common.CompletableResultCode flush(){return io.opentelemetry.sdk.common.CompletableResultCode.ofSuccess();}
            public io.opentelemetry.sdk.common.CompletableResultCode shutdown(){return io.opentelemetry.sdk.common.CompletableResultCode.ofSuccess();}
        };
        var resource=io.opentelemetry.sdk.resources.Resource.create(io.opentelemetry.api.common.Attributes.builder().put("service.name","private-ttft-fixture").put("system_key","private-ttft-fixture").put("producer.id","private-ttft-fixture").build());
        try(var owner=new GenAiModelMeter(new OwnedSdkNativeMeterSource(exporter,resource,Duration.ofHours(1),Duration.ofHours(1),System::nanoTime,GenAiModelMeter.SCOPE))){
            var onlyId=chunk("");onlyId.setToolCalls(List.of(new ToolCall("id","function",null,null,0)));
            var tool=chunk("");tool.setToolCalls(List.of(new ToolCall(null,"function","transfer","{",0)));
            var raw=new FixtureModel(()->new Chunks(List.of(onlyId,tool,chunk("later"))));var witnesses=new CopyOnWriteArrayList<NativeModelMeterObservation.FirstOutput>();
            bound("sdk",()->{var m=NativeModelMeterObservation.actualProvider(raw,owner.recorder(),witnesses::add);var it=m.stream(MESSAGES,OPTIONS);while(it.hasNext())it.next();m.invoke(MESSAGES,OPTIONS).toCompletableFuture().join();return null;});
            require(owner.forceFlush().join(2,TimeUnit.SECONDS).isSuccess(),"SDK flush");
            var first=collected.stream().filter(m->m.getName().equals(GenAiModelMeter.FIRST_OUTPUT)).toList();require(first.size()==1,"one SDK first-output metric");
            var metric=first.get(0);var points=metric.getHistogramData().getPoints();require(points.size()==1&&metric.getUnit().equals("s"),"seconds histogram one point");
            var point=points.iterator().next();require(point.getCount()==1&&Boolean.TRUE.equals(point.getAttributes().get(io.opentelemetry.api.common.AttributeKey.booleanKey("streaming"))),"one streaming sample, sync no increment");
            var w=witnesses.get(0);require(w.firstOutputKind().equals("TOOL_CALL")&&Math.abs(point.getSum()-w.elapsedNanos()/1_000_000_000d)<1e-9,"histogram/witness same effective tool event");
            require(point.getAttributes().size()==3,"no run/session/trace metric labels");
            var obs=owner.observations();require(obs.size()==2&&obs.get(1).firstOutputNanos()==null,"sync retains duration without first output");
            var summary=Map.of("evidenceScope","native OTel SDK MetricData from unit-only dispatch fixture, no real provider claim", "name",metric.getName(),"scope",metric.getInstrumentationScopeInfo().getName(),"unit",metric.getUnit(),"count",point.getCount(),"sum",point.getSum(),"attributes",point.getAttributes().toString(),"startEpochNanos",point.getStartEpochNanos(),"epochNanos",point.getEpochNanos(),"kind",w.firstOutputKind());
            Files.writeString(Path.of(System.getProperty("gate.output"),"sdk-metricdata-component.json"),new com.fasterxml.jackson.databind.ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(summary));
        }
    }
    static void realLoopback()throws Exception{
        var sent=new CountDownLatch(1);var disconnected=new CountDownLatch(1);var stop=new AtomicBoolean();var wire=new AtomicReference<String>();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);var httpThreads=Executors.newSingleThreadExecutor(r->{var t=new Thread(r,"only-loopback");t.setDaemon(true);return t;});server.setExecutor(httpThreads);
        server.createContext("/v1/chat/completions",exchange->{
            realRequests.incrementAndGet();wire.set(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
            exchange.getResponseHeaders().set("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0);
            try(var body=exchange.getResponseBody()){
                body.write(("data: {\"id\":\"real-local-1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\"}}]}\n\n"+
                  "data: {\"id\":\"real-local-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{\\\"ok\\\":true}\"}}]}\n\n"+
                  "data: {\"id\":\"real-local-1\",\"choices\":[],\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":3,\"total_tokens\":10}}\n\n").getBytes(StandardCharsets.UTF_8));body.flush();sent.countDown();
                // Keep the physical body open until the real client closes it; no second HTTP request.
                while(!stop.get()){body.write((':'+"keepalive"+" ".repeat(8192)+"\n\n").getBytes(StandardCharsets.UTF_8));body.flush();try{Thread.sleep(15);}catch(InterruptedException e){break;}}
            }catch(java.io.IOException clientClosed){disconnected.countDown();}finally{exchange.close();}
        });server.start();
        var witnesses=new CopyOnWriteArrayList<NativeModelMeterObservation.FirstOutput>();var meter=new Spy();
        try(var engine=new ProviderStreamMessageModel.Engine()){
            var raw=new Model(ModelClientConfig.builder().clientProvider("openai").apiBase("http://127.0.0.1:"+server.getAddress().getPort()+"/v1").apiKey("loopback-fixture").maxRetries(0).timeout(3).build(),ModelRequestConfig.builder().modelName("loopback-fixture").build());
            var props=new Properties();props.setProperty("bank.provider-stream-message.enabled","true");
            var model=ProviderStreamMessageModel.configured(raw,meter,props,engine,LIMITS,witnesses::add);
            var f=bound("real",()->invoke(model));require(sent.await(2,TimeUnit.SECONDS),"one loopback stream received");await(()->witnesses.size()==1);await(()->!meter.samples.get(0).usage.isEmpty());
            long before=System.nanoTime();require(f.cancel(true),"cancel wins");cleanup(f);await(()->engine.activeJobs()==0);
            require(disconnected.await(2,TimeUnit.SECONDS),"server observed physical socket body close");
            require(realRequests.get()==1,"exactly one HTTP request, no fallback");
            var request=new com.fasterxml.jackson.databind.ObjectMapper().readTree(wire.get());require(request.path("stream").asBoolean()&&request.path("stream_options").path("include_usage").asBoolean(),"real Core streaming usage request");
            require(request.path("max_tokens").asInt()==99&&request.path("tools").size()==1,"real tools/options retained");
            var s=meter.samples.get(0);var w=witnesses.get(0);require(s.first.equals(List.of(w.firstOutputMonotonicNanos()))&&s.terminal.size()==1,"one real owner first and terminal");
            require(w.firstOutputKind().equals("TEXT")&&w.request().turnId().equals("treal")&&w.modelExecutionId().equals(s.call.modelExecutionId()),"real callback same identity");
            require(s.usage.get(0).inputTokens()==7&&s.usage.get(0).outputTokens()==3,"actual provider usage preserved");
            var artifact=Map.of("sourceVersion",w.sourceVersion(),"firstOutputKind",w.firstOutputKind(),"modelExecutionId",w.modelExecutionId(),"dispatchMonotonicNanos",w.dispatchMonotonicNanos(),"dispatchEpochNanos",w.dispatchEpochNanos(),"firstOutputMonotonicNanos",w.firstOutputMonotonicNanos(),"elapsedNanos",w.elapsedNanos(),"firstOutputEpochNanos",w.firstOutputEpochNanos(),"cleanupElapsedNanos",System.nanoTime()-before,"physicalCleanup",f.physicalCleanup().toCompletableFuture().get());
            Files.writeString(Path.of(System.getProperty("gate.output"),"real-callback.json"),new com.fasterxml.jackson.databind.ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(artifact));
        }finally{stop.set(true);server.stop(0);httpThreads.shutdownNow();}
    }
}
