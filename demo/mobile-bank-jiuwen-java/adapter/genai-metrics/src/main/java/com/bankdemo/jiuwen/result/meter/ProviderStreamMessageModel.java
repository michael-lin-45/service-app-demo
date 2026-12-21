package com.bankdemo.jiuwen.result.meter;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.*;
import io.opentelemetry.context.Context;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;

/** Opt-in internal stream consumption. External callers still receive one complete AssistantMessage. */
public final class ProviderStreamMessageModel extends Model {
    public record Limits(Duration maximumDuration,int maximumChunks,int maximumCharacters) {
        public Limits {
            Objects.requireNonNull(maximumDuration);
            if(maximumDuration.isZero()||maximumDuration.isNegative()||maximumDuration.compareTo(Duration.ofMinutes(3))>0
                    ||maximumChunks<1||maximumChunks>100_000||maximumCharacters<1||maximumCharacters>8_000_000)
                throw new IllegalArgumentException("STREAM_LIMITS_INVALID");
        }
    }
    /** One owned bounded pool; caller must close at the same lifecycle as the owning bank model. */
    public static final class Engine implements AutoCloseable {
        private final ThreadPoolExecutor workers=pool("provider-stream",2);
        private final ThreadPoolExecutor closers=pool("provider-close",2);
        private final ScheduledThreadPoolExecutor deadlines=new ScheduledThreadPoolExecutor(1,factory("provider-deadline"));
        { deadlines.setRemoveOnCancelPolicy(true); }
        private final Set<Job> jobs=ConcurrentHashMap.newKeySet();
        private final AtomicBoolean closed=new AtomicBoolean();
        private static ThreadFactory factory(String name){return r->{var t=new Thread(r,name);t.setDaemon(true);return t;};}
        private static ThreadPoolExecutor pool(String name,int size){return new ThreadPoolExecutor(size,size,0,TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(8),factory(name),new ThreadPoolExecutor.AbortPolicy());}
        public int activeJobs(){return jobs.size();}
        public void close(){
            if(!closed.compareAndSet(false,true))return;
            for(var job:List.copyOf(jobs))job.result.cancel(true);
            workers.shutdown();deadlines.shutdownNow();
            try{if(!workers.awaitTermination(2,TimeUnit.SECONDS))workers.shutdownNow();
                closers.shutdown();
                if(!closers.awaitTermination(2,TimeUnit.SECONDS))closers.shutdownNow();}
            catch(InterruptedException interrupted){workers.shutdownNow();closers.shutdownNow();Thread.currentThread().interrupt();}
        }
    }
    public static final class StreamResult extends CompletableFuture<AssistantMessage> {
        private final CompletableFuture<String> physicalCleanup=new CompletableFuture<>();
        private volatile Runnable stop=()->{};
        /** Cancellation completion alone never claims the physical body has stopped. */
        public CompletionStage<String> physicalCleanup(){return physicalCleanup;}
        @Override public boolean cancel(boolean interrupt){
            boolean won=super.cancel(interrupt);if(won)stop.run();return won;
        }
    }
    private final Model measured;
    private final Engine engine;
    private final Limits limits;
    private ProviderStreamMessageModel(Model measured,Engine engine,Limits limits){
        super(Objects.requireNonNull(measured));this.measured=measured;this.engine=Objects.requireNonNull(engine);this.limits=Objects.requireNonNull(limits);
    }
    /** Default is disabled. This is the only assembly entry; observation is INSIDE the stream adapter. */
    public static Model configured(Model original,NativeExecutionMeter meter,Properties properties,Engine engine,Limits limits,
            Consumer<NativeModelMeterObservation.FirstOutput> witness) {
        var measured=NativeModelMeterObservation.actualProvider(original,meter,witness);
        if(!Boolean.parseBoolean(properties.getProperty("bank.provider-stream-message.enabled","false")))return measured;
        if(original.getModelClientConfig()==null||original.getModelClientConfig().getMaxRetries()!=0)
            throw new IllegalArgumentException("STREAM_REQUIRES_EXPLICIT_ZERO_PROVIDER_RETRIES");
        return new ProviderStreamMessageModel(measured,engine,limits);
    }
    /** Separate explicit mode; default-off retains the original Agent-mode invoke/parser behavior. */
    public static Model configuredWorkflow(Model original,NativeExecutionMeter meter,Properties properties,Engine engine,Limits limits,
            WorkflowCallAdmission admission,Consumer<NativeModelMeterObservation.FirstOutput> witness){
        if(!Boolean.parseBoolean(properties.getProperty("bank.provider-stream-message.enabled","false")))
            return NativeModelMeterObservation.actualProvider(original,meter,witness);
        var measured=NativeModelMeterObservation.actualWorkflowProvider(original,meter,admission,witness);
        if(original.getModelClientConfig()==null||original.getModelClientConfig().getMaxRetries()!=0)
            throw new IllegalArgumentException("STREAM_REQUIRES_EXPLICIT_ZERO_PROVIDER_RETRIES");
        return new ProviderStreamMessageModel(measured,engine,limits);
    }
    /** Test-only/package-private seam; avoids pretending an in-memory model is a provider dispatch. */
    static ProviderStreamMessageModel consuming(Model measured,Engine engine,Limits limits){return new ProviderStreamMessageModel(measured,engine,limits);}
    @Override public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages,ModelInvokeOptions options){
        Objects.requireNonNull(messages);
        var job=new Job(messages,options);job.result.stop=job::stop;
        if(engine.closed.get()){job.result.completeExceptionally(new RejectedExecutionException("STREAM_ENGINE_CLOSED"));job.result.physicalCleanup.complete("NO_RESOURCE");return job.result;}
        engine.jobs.add(job);
        try{
            // Core stream parsing is incremental; arbitrary stateful parsers cannot be assumed equivalent to invoke.
            // Four current bank callers use no output parser. Reject unsupported opt-in calls before any request.
            if(options!=null&&options.getOutputParser()!=null)throw new IllegalArgumentException("STREAM_OUTPUT_PARSER_REQUIRES_COMPATIBILITY_ADAPTER");
            // Core timeout is a legacy response-header wait setting, not the business role's wall-clock budget.
            // The caller supplies its remaining role budget explicitly through Limits; never reinterpret options.
            long nanos=limits.maximumDuration().toNanos();
            job.deadline=engine.deadlines.schedule(()->{if(job.result.completeExceptionally(new TimeoutException("STREAM_DEADLINE")))job.stop();},nanos,TimeUnit.NANOSECONDS);
            engine.workers.execute(job);
        }catch(RuntimeException failure){job.result.completeExceptionally(failure);job.finishWithoutResource();}
        return job.result;
    }
    /** Explicit stream callers keep the original measured streaming interface, without invoke aggregation. */
    @Override public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages,ModelInvokeOptions options){return measured.stream(messages,options);}

    private final class Job implements Runnable {
        final List<BaseMessage> messages;final ModelInvokeOptions options;
        final Context context=Context.current();
        final TrustedExecution.P05RequestContext request=TrustedExecution.currentP05Request();
        final TrustedExecution.AgentExecutionIdentity agent=TrustedExecution.currentAgent();
        final StreamResult result=new StreamResult();
        final AtomicBoolean stopped=new AtomicBoolean(),closeStarted=new AtomicBoolean();
        volatile Iterator<AssistantMessageChunk> iterator;volatile Thread worker;volatile ScheduledFuture<?> deadline;
        Job(List<BaseMessage> messages,ModelInvokeOptions options){this.messages=messages;this.options=options;}
        void stop(){stopped.set(true);closePhysical();Thread current=worker;if(current!=null)current.interrupt();}
        void closePhysical(){
            var current=iterator;if(current==null||!closeStarted.compareAndSet(false,true))return;
            Runnable cleanup=()->{
                try(var scope=context.makeCurrent();AutoCloseable p=request==null?()->{}:TrustedExecution.bindP05Request(request);
                    AutoCloseable a=agent==null?()->{}:TrustedExecution.bindAgent(agent)){
                    if(current instanceof AutoCloseable closeable){closeable.close();result.physicalCleanup.complete("PHYSICAL_CLOSE_COMPLETED");}
                    else result.physicalCleanup.completeExceptionally(new IllegalStateException("STREAM_NOT_CLOSEABLE"));
                }catch(Exception failure){result.physicalCleanup.completeExceptionally(failure);}
            };
            try{engine.closers.execute(cleanup);}catch(RejectedExecutionException rejected){
                // A late header acquisition after owner shutdown still closes on its own bounded worker.
                // Never block the timeout/cancellation caller, and never turn a rejected close into a success receipt.
                if(Thread.currentThread()==worker)cleanup.run();
                else {closeStarted.set(false);result.physicalCleanup.completeExceptionally(rejected);}
            }
        }
        void finishWithoutResource(){if(deadline!=null)deadline.cancel(false);engine.jobs.remove(this);result.physicalCleanup.complete("NO_RESOURCE");}
        public void run(){
            worker=Thread.currentThread();
            try(var scope=context.makeCurrent();AutoCloseable p=request==null?()->{}:TrustedExecution.bindP05Request(request);
                AutoCloseable a=agent==null?()->{}:TrustedExecution.bindAgent(agent)){
                if(stopped.get()||result.isDone())return;
                iterator=measured.stream(messages,options);
                if(stopped.get()){closePhysical();return;}
                AssistantMessageChunk merged=null;int chunks=0;long characters=0;
                while(!stopped.get()&&iterator.hasNext()){
                    if(stopped.get())break;
                    var chunk=iterator.next();if(chunk==null)continue;
                    if(++chunks>limits.maximumChunks())throw new IllegalStateException("STREAM_CHUNK_LIMIT");
                    Object content=chunk.getContent();if(content instanceof String text)characters+=text.length();
                    if(chunk.getReasoningContent()!=null)characters+=chunk.getReasoningContent().length();
                    if(chunk.getToolCalls()!=null)for(var tool:chunk.getToolCalls())if(tool!=null){
                        if(tool.getName()!=null)characters+=tool.getName().length();if(tool.getArguments()!=null)characters+=tool.getArguments().length();}
                    if(characters>limits.maximumCharacters())throw new IllegalStateException("STREAM_CHARACTER_LIMIT");
                    merged=merged==null?chunk:merged.merge(chunk);
                }
                if(!stopped.get()){
                    if(merged==null)throw new IllegalStateException("STREAM_EMPTY_RESPONSE");
                    // Core merge preserves provider Usage and fragmented tool identity/arguments.
                    var full=AssistantMessage.builder().role(merged.getRole()).content(merged.getContent()).toolCalls(merged.getToolCalls())
                            .usageMetadata(merged.getUsageMetadata()).finishReason(merged.getFinishReason()).parserContent(merged.getParserContent())
                            .reasoningContent(merged.getReasoningContent()).promptTokenIds(merged.getPromptTokenIds())
                            .completionTokenIds(merged.getCompletionTokenIds()).logprobs(merged.getLogprobs()).build();
                    result.complete(full);
                }
            }catch(Throwable failure){if(!result.isDone())result.completeExceptionally(failure);}
            finally{
                if(deadline!=null)deadline.cancel(false);closePhysical();
                if(iterator==null)result.physicalCleanup.complete("NO_RESOURCE");
                worker=null;engine.jobs.remove(this);
                // Executor workers must not leak request scope or cancellation interrupt into the next job.
                Thread.interrupted();
            }
        }
    }
}
