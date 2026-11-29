package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.*;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.*;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.resources.Resource;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.core.env.Environment;

/** Private deployment owner for native Agent/tool metrics. No Agent/turn duration aliases. */
final class WorkflowAgentMetrics implements AutoCloseable {
    record Observation(TrustedExecution.AgentExecutionIdentity identity,Long start,Long end,
                       String nativeReason,String result,boolean measurementSubmitted,String reason) { }
    private final OwnedSdkNativeMeterSource source;
    private final NativeExecutionMeter meter;
    private final WorkflowNativeEvidenceExporter evidence;
    private final WorkflowToolBodyObservation workflowTools;
    private final List<Observation> observations=new ArrayList<>();
    private long lost;
    private final java.util.concurrent.ConcurrentHashMap<String,Scope> active=new java.util.concurrent.ConcurrentHashMap<>();
    WorkflowAgentMetrics(OwnedSdkNativeMeterSource source,NativeExecutionMeter meter){this(source,meter,WorkflowNativeEvidenceExporter.disabled());}
    WorkflowAgentMetrics(OwnedSdkNativeMeterSource source,NativeExecutionMeter meter,WorkflowNativeEvidenceExporter evidence){
        this.source=source;this.meter=Objects.requireNonNull(meter);this.evidence=Objects.requireNonNull(evidence);
        this.workflowTools=new WorkflowToolBodyObservation(source==null?null:source.meter()
                .counterBuilder(OtelNativeExecutionMeter.TOOL_COUNT_NAME).setUnit("{call}")
                .setDescription("Real tool executions from the adapter execution boundary").build(),
                source==null?()->false:source::recordingEnabled);
    }
    WorkflowToolBodyObservation workflowTools(){return workflowTools;}
    static WorkflowAgentMetrics configured(Environment env) {
        if(!"agent".equals(env.getProperty("workflow.bank.execution-mode"))
                ||env.getProperty("bank.native-execution-meter.enabled",Boolean.class,false))
            throw new IllegalArgumentException("WORKFLOW_NATIVE_OWNER_CONFLICT");
        String p="bank.native-metrics.";String system=env.getProperty(p+"system-key","");String service=env.getProperty(p+"service-name","");String producer=env.getProperty(p+"producer-id","");
        if(!"BANK_AGENT_TOOL_V1".equals(env.getProperty(p+"source-version"))
                ||!WorkflowBankApplication.SYSTEM_KEY.equals(system)||!WorkflowBankApplication.PRODUCER.equals(service)
                ||!producer.matches("[A-Za-z][A-Za-z0-9_.:-]{0,127}"))throw new IllegalArgumentException("WORKFLOW_NATIVE_SOURCE_IDENTITY_REQUIRED");
        long interval=env.getProperty(p+"interval-ms",Long.class,10000L),fresh=env.getProperty(p+"freshness-ms",Long.class,30000L),timeout=env.getProperty(p+"timeout-ms",Long.class,5000L);
        if(interval<100||interval>3600000||fresh<interval||fresh>7200000||timeout<=0||timeout>30000)throw new IllegalArgumentException("WORKFLOW_NATIVE_TIMING_INVALID");
        String token=env.getProperty("OBS_INGEST_TOKEN","");var headers=token.isBlank()?Map.<String,String>of():Map.of("Authorization","Bearer "+token);
        var source=source(env,Resource.create(Attributes.builder().put("system_key",system).put("service.name",service).put("producer.id",producer).build()),Duration.ofMillis(interval),Duration.ofMillis(fresh),Duration.ofMillis(timeout),headers);
        try{return new WorkflowAgentMetrics(source,new OtelNativeExecutionMeter(source.meter(),source::recordingEnabled,source::exporting,false),WorkflowNativeEvidenceExporter.configured(env));}
        catch(RuntimeException|Error failure){source.close();throw failure;}
    }
    /** Opt-in evidence decorates the one existing exporter; disabled uses the original factory unchanged. */
    static OwnedSdkNativeMeterSource source(Environment env,Resource resource,Duration interval,Duration fresh,Duration timeout,Map<String,String> headers) {
        String endpoint=env.getProperty("bank.native-metrics.endpoint","");
        if(!env.getProperty("workflow.bank.tool-metric-evidence.enabled",Boolean.class,false))
            return OwnedSdkNativeMeterSource.otlp(endpoint,resource,interval,fresh,timeout,headers);
        java.net.URI uri;
        try{uri=java.net.URI.create(endpoint);}catch(RuntimeException invalid){throw new IllegalArgumentException("METER_ENDPOINT_INVALID");}
        if(!("http".equals(uri.getScheme())||"https".equals(uri.getScheme()))||uri.getHost()==null
                ||uri.getUserInfo()!=null||uri.getQuery()!=null||uri.getFragment()!=null||!"/v1/metrics".equals(uri.getPath()))
            throw new IllegalArgumentException("METER_ENDPOINT_INVALID");
        if(timeout.isNegative()||timeout.isZero())throw new IllegalArgumentException("METER_TIMEOUT_INVALID");
        var binding=new WorkflowToolMetricEvidenceExporter.Binding(env.getProperty("workflow.bank.tool-metric-evidence.candidate-sha256",""),
                env.getProperty("workflow.bank.tool-metric-evidence.runtime-id",""),ProcessHandle.current().pid());
        if(!binding.candidateSha256().equalsIgnoreCase(env.getProperty("workflow.bank.closure-fingerprint","")))
            throw new IllegalArgumentException("METRIC_EVIDENCE_CANDIDATE_MISMATCH");
        var path=evidenceDirectory(env,binding);
        var limits=new WorkflowToolMetricEvidenceExporter.Limits(env.getProperty("workflow.bank.tool-metric-evidence.max-exports",Integer.class,6),
                env.getProperty("workflow.bank.tool-metric-evidence.max-bytes",Long.class,65536L),
                env.getProperty("workflow.bank.tool-metric-evidence.max-seconds",Integer.class,120));
        var builder=io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter.builder().setEndpoint(endpoint).setTimeout(timeout);
        headers.forEach(builder::addHeader);
        var delegate=builder.build();
        try{return new OwnedSdkNativeMeterSource(new WorkflowToolMetricEvidenceExporter(delegate,WorkflowToolMetricEvidenceExporter.directory(path),binding,limits,System::nanoTime),resource,interval,fresh,System::nanoTime);}
        catch(RuntimeException|Error failure){delegate.close();throw failure;}
    }
    static java.nio.file.Path evidenceDirectory(Environment env,WorkflowToolMetricEvidenceExporter.Binding binding) {
        String data=env.getProperty("workflow.bank.data-dir","");
        if(data.isBlank())throw new IllegalArgumentException("METRIC_EVIDENCE_RUN_DATA_REQUIRED");
        var declared=java.nio.file.Path.of(data);
        if(!declared.isAbsolute()||declared.getParent()==null||!binding.runtimeId().equals(declared.getParent().getFileName().toString()))
            throw new IllegalArgumentException("METRIC_EVIDENCE_RUN_DIRECTORY_MISMATCH");
        try {
            var real=declared.toRealPath();
            var expected=real.resolve("tool-metric-evidence");
            String configured=env.getProperty("workflow.bank.tool-metric-evidence.directory",expected.toString());
            if(!java.nio.file.Path.of(configured).toAbsolutePath().normalize().equals(expected))
                throw new IllegalArgumentException("METRIC_EVIDENCE_RUN_DIRECTORY_MISMATCH");
            if(java.nio.file.Files.exists(expected)&&!expected.toRealPath().equals(expected))
                throw new IllegalArgumentException("METRIC_EVIDENCE_DIRECTORY_REDIRECTED");
            return expected;
        } catch(java.io.IOException failure){throw new IllegalArgumentException("METRIC_EVIDENCE_RUN_DATA_UNAVAILABLE");}
    }
    synchronized List<Observation> observations(){return List.copyOf(observations);}
    synchronized long lostObservations(){return lost;}
    private synchronized void append(Observation row){if(observations.size()>=2048){lost++;return;}observations.add(row);}
    Scope bind(ReActAgent agent,WorkflowRequestContext request){
        var identity=new TrustedExecution.AgentExecutionIdentity(agent.getCard().getName(),agent.getCard().getId(),request.sessionId(),request.inputTurnId());
        var scope=new Scope(identity);
        try {
            if(active.putIfAbsent(identity.executionId(),scope)!=null){synchronized(this){lost++;}return null;}
            agent.registerCallback(AgentCallbackEvent.BEFORE_INVOKE, context -> {
                if (context.getAgent() == agent) scope.started();
                return null;
            }, Integer.MIN_VALUE).toCompletableFuture().join();
            agent.registerCallback(AgentCallbackEvent.AFTER_INVOKE, context -> {
                if (context.getAgent() == agent) scope.ended(context.getTerminationReason(), context.getException());
                return null;
            }, Integer.MAX_VALUE).toCompletableFuture().join();
            return scope;
        } catch(Throwable observationFailure){scope.close();synchronized(this){lost++;}return null;}
    }
    void toolBody(WorkflowToolBodyLedger.Event event){
        if(event.phase()==WorkflowToolBodyLedger.Phase.ENTER||event.identityState()!=WorkflowToolBodyLedger.IdentityState.BOUND||event.identity()==null)return;
        try {
            var scope=event.agent()==null?null:active.get(event.agent().executionId());
            if(scope==null){synchronized(this){lost++;}return;}
            var id=event.identity();
            synchronized(scope){if(scope.start==null||!scope.toolClaims.add(id.invocationId()+"\u0000"+id.executionOrdinal()))return;}
            meter.toolExecuted(new TrustedExecution.TrustedToolExecution(id.invocationId(),id.executionOrdinal(),id.toolName(),event.phase()==WorkflowToolBodyLedger.Phase.THROW?TrustedExecution.FAILED:TrustedExecution.COMPLETED));
        }
        catch(Throwable observationFailure){synchronized(this){lost++;}}
    }
    void exportActual(WorkflowToolBodyLedger ledger,Scope scope,WorkflowRequestContext request){
        if(!evidence.enabled())return;
        try{evidence.export(ledger,observations(),lostObservations(),scope==null?null:scope.identity,request);}
        catch(Throwable observationFailure){synchronized(this){lost++;}}
    }
    final class Scope implements AutoCloseable {
        final TrustedExecution.AgentExecutionIdentity identity;
        private Long start,end;private AgentTerminationReason terminal;private boolean nativeCancellation;private NativeExecutionMeter.AgentMeasurement measurement;private AutoCloseable context;
        private final AtomicBoolean settled=new AtomicBoolean();
        private final AtomicBoolean closed=new AtomicBoolean();
        private final Set<String> toolClaims=new HashSet<>();
        Scope(TrustedExecution.AgentExecutionIdentity identity){this.identity=identity;}
        synchronized void started(){
            if(start!=null||closed.get())return;
            start=System.nanoTime();
            try{context=TrustedExecution.bindAgent(identity);measurement=meter.beginAgent(new TrustedExecution.TrustedAgentCall(identity,start));}
            catch(Throwable failure){synchronized(WorkflowAgentMetrics.this){lost++;}}
        }
        private boolean cancellationType(Throwable failure){
            for(int depth=0;failure!=null&&depth<8;depth++){
                if(failure instanceof java.util.concurrent.CancellationException||failure instanceof InterruptedException)return true;
                Throwable next=failure.getCause();if(next==failure)break;failure=next;
            }
            return false;
        }
        synchronized void ended(AgentTerminationReason reason,Throwable nativeFailure){
            if(!closed.get()&&start!=null&&end==null&&reason!=null){
                end=System.nanoTime();terminal=reason;
                // Capture type only, never exception text/content. A recovered final text stays completed.
                if(reason==AgentTerminationReason.ERROR||reason==AgentTerminationReason.MODEL_ERROR)
                    try{nativeCancellation=cancellationType(nativeFailure)||Thread.currentThread().isInterrupted();}
                    catch(Throwable observationFailure){synchronized(WorkflowAgentMetrics.this){lost++;}}
            }
        }
        void returned(){try{settle(null);}catch(Throwable observationFailure){synchronized(WorkflowAgentMetrics.this){lost++;}}}
        void threw(Throwable failure){try{settle(failure);}catch(Throwable observationFailure){synchronized(WorkflowAgentMetrics.this){lost++;}}}
        private synchronized void settle(Throwable failure){
            if(!settled.compareAndSet(false,true))return;
            String outcome=null,reason=null;
            if(start==null)reason="PRESTART_NOT_OBSERVED";
            else if(end==null||terminal==null)reason="NATIVE_TERMINAL_NOT_OBSERVED";
            else if(cancellationType(failure)||nativeCancellation||(Thread.currentThread().isInterrupted()&&(failure!=null||terminal==AgentTerminationReason.ERROR||terminal==AgentTerminationReason.MODEL_ERROR)))outcome="cancelled";
            else if(terminal==AgentTerminationReason.TEXT_TERMINATION&&failure==null)outcome="completed";
            else if(terminal==AgentTerminationReason.ERROR||terminal==AgentTerminationReason.MODEL_ERROR||terminal==AgentTerminationReason.MAX_ITERATIONS)outcome="error";
            else reason="UNQUALIFIED_NATIVE_TERMINATION";
            boolean recorded=false;
            if(outcome!=null&&measurement!=null)try{measurement.finish(new TrustedExecution.TrustedAgentCompletion(outcome,end));recorded=meter.recordingEnabled();}catch(Throwable observerFailure){reason="METER_OBSERVATION_FAILED";}
            append(new Observation(identity,start,end,terminal==null?null:terminal.name(),outcome,recorded,reason));
        }
        @Override public void close(){
            if(!closed.compareAndSet(false,true))return;
            // Resource close is not a terminal sample; forced/missing end stays missing.
            try{if(context!=null)context.close();}catch(Throwable failure){synchronized(WorkflowAgentMetrics.this){lost++;}}
            finally{active.remove(identity.executionId(),this);}
        }
    }
    CompletableResultCode forceFlush(){return source==null?CompletableResultCode.ofSuccess():source.forceFlush();}
    @Override public void close(){if(source!=null)source.close();}
}
