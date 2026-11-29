package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.TrustedExecution;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.springframework.core.env.Environment;

/** Private, opt-in export of existing observations; never a business or acceptance decision. */
final class WorkflowNativeEvidenceExporter {
    static final String VERSION="BANK_NATIVE_EXECUTION_SNAPSHOT_V1";
    static final Path PRIVATE_ROOT=Path.of("E:/CodexScratch/1101/agent3/r2-1115").toAbsolutePath().normalize();
    private static final Pattern OPAQUE=Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final Pattern UNSAFE=Pattern.compile("(?i)(?:sk|ak)-[A-Za-z0-9]{8,}|(?<!\\d)1[3-9]\\d{9}(?!\\d)|(?<!\\d)\\d{15,19}(?!\\d)");
    private final Path directory;
    private final String runId;
    private final ObjectMapper mapper;
    private final AtomicLong failures=new AtomicLong(),exports=new AtomicLong();
    private volatile String lastState="DISABLED";
    private WorkflowNativeEvidenceExporter(Path directory,String runId){this.directory=directory;this.runId=runId;this.mapper=directory==null?null:new ObjectMapper();}
    static WorkflowNativeEvidenceExporter disabled(){return new WorkflowNativeEvidenceExporter(null,null);}
    static WorkflowNativeEvidenceExporter configured(Environment env){
        String p="workflow.bank.native-evidence.";
        if(!env.getProperty(p+"enabled",Boolean.class,false))return disabled();
        if(!"agent".equals(env.getProperty("workflow.bank.execution-mode"))
                ||!env.getProperty("workflow.bank.native-metrics.enabled",Boolean.class,false)
                ||!VERSION.equals(env.getProperty(p+"version")))throw new IllegalArgumentException("NATIVE_EVIDENCE_OWNER_VERSION_REQUIRED");
        return create(Path.of(env.getProperty(p+"directory","")),env.getProperty(p+"run-id",""));
    }
    static WorkflowNativeEvidenceExporter create(Path target,String run){
        safe(run);
        try{
            if(!target.isAbsolute())throw new IllegalArgumentException("NATIVE_EVIDENCE_ABSOLUTE_PRIVATE_E_REQUIRED");
            Path normalized=target.normalize();
            if(!normalized.startsWith(PRIVATE_ROOT)||normalized.equals(PRIVATE_ROOT)
                    ||!normalized.getParent().toRealPath().startsWith(PRIVATE_ROOT.toRealPath()))
                throw new IllegalArgumentException("NATIVE_EVIDENCE_OUTSIDE_NAMED_PRIVATE_E");
            Files.createDirectory(normalized); // New owned directory only, no existing path replacement.
            var exporter=new WorkflowNativeEvidenceExporter(normalized.toRealPath(),run);exporter.lastState="ENABLED_NO_EXPORT";return exporter;
        }catch(java.io.IOException e){throw new IllegalArgumentException("NATIVE_EVIDENCE_NEW_DIRECTORY_REQUIRED");}
    }
    boolean enabled(){return directory!=null;}
    long failures(){return failures.get();}
    long exports(){return exports.get();}
    String lastState(){return lastState;}
    private static String safe(String s){
        if(s==null||!OPAQUE.matcher(s).matches()||UNSAFE.matcher(s).find())throw new IllegalArgumentException("NATIVE_EVIDENCE_UNSAFE_ID");return s;
    }
    private static Map<String,Object> identity(TrustedExecution.AgentExecutionIdentity id){
        var m=new LinkedHashMap<String,Object>();
        if(id==null)return m;
        m.put("agentId",safe(id.agentId()));m.put("executionId",safe(id.executionId()));
        m.put("sessionId",safe(id.sessionId()));m.put("inputTurnId",safe(id.inputTurnId()));return m;
    }
    private static Map<String,Object> body(WorkflowToolBodyLedger.Event e){
        var m=new LinkedHashMap<String,Object>();m.put("bodyOccurrenceId",safe(e.bodyOccurrenceId()));
        m.put("phase",e.phase().name());m.put("identityState",e.identityState().name());
        if(e.errorCategory()!=null&&!Set.of("ERROR","EXCEPTION").contains(e.errorCategory()))throw new IllegalArgumentException("NATIVE_EVIDENCE_ERROR_CATEGORY");
        m.put("monotonicNanos",e.monotonicNanos());m.put("threadId",e.threadId());m.put("errorCategory",e.errorCategory());
        m.put("agent",identity(e.agent()));
        if(e.identity()!=null){var t=e.identity();var x=new LinkedHashMap<String,Object>();
            x.put("invocationId",safe(t.invocationId()));x.put("executionOrdinal",t.executionOrdinal());x.put("retryIndex",t.retryIndex());
            x.put("toolCallId",t.toolCallId()==null?null:safe(t.toolCallId()));x.put("toolName",safe(t.toolName()));m.put("tool",x);
        }else m.put("tool",null);
        return m;
    }
    private static Map<String,Object> agent(WorkflowAgentMetrics.Observation row){
        if(row.nativeReason()!=null&&!row.nativeReason().matches("[A-Z][A-Z0-9_]{0,63}"))throw new IllegalArgumentException("NATIVE_EVIDENCE_REASON_ENUM");
        if(row.result()!=null&&!Set.of("completed","error","cancelled").contains(row.result()))throw new IllegalArgumentException("NATIVE_EVIDENCE_RESULT_ENUM");
        if(row.reason()!=null&&!Set.of("PRESTART_NOT_OBSERVED","NATIVE_TERMINAL_NOT_OBSERVED","UNQUALIFIED_NATIVE_TERMINATION","METER_OBSERVATION_FAILED").contains(row.reason()))throw new IllegalArgumentException("NATIVE_EVIDENCE_MISSING_REASON_ENUM");
        var m=new LinkedHashMap<String,Object>();m.put("identity",identity(row.identity()));
        m.put("beforeInvokeMonotonicNanos",row.start());m.put("afterInvokeMonotonicNanos",row.end());
        m.put("nativeReason",row.nativeReason());m.put("result",row.result());
        m.put("measurementSubmitted",row.measurementSubmitted());m.put("missingReason",row.reason());return m;
    }
    private static boolean completeBodies(List<WorkflowToolBodyLedger.Event> events){
        if(events.isEmpty())return false;
        var groups=new LinkedHashMap<String,List<WorkflowToolBodyLedger.Event>>();
        for(var e:events){if(e.identityState()!=WorkflowToolBodyLedger.IdentityState.BOUND||e.identity()==null)return false;
            groups.computeIfAbsent(e.bodyOccurrenceId(),k->new ArrayList<>()).add(e);}
        for(var group:groups.values()){
            if(group.size()!=2||group.get(0).phase()!=WorkflowToolBodyLedger.Phase.ENTER
                    ||group.get(1).phase()==WorkflowToolBodyLedger.Phase.ENTER
                    ||!group.get(0).identity().equals(group.get(1).identity())
                    ||group.get(1).monotonicNanos()<group.get(0).monotonicNanos())return false;
        }return true;
    }
    void export(WorkflowToolBodyLedger ledger,List<WorkflowAgentMetrics.Observation> allObservations,long agentLost,
                TrustedExecution.AgentExecutionIdentity scope,WorkflowRequestContext request){
        if(!enabled())return;
        try{
            String session=safe(request.sessionId()),turn=safe(request.inputTurnId());
            boolean owner=scope!=null&&scope.sessionId().equals(session)&&scope.inputTurnId().equals(turn);
            var allEvents=ledger.snapshot();
            var events=owner?allEvents.stream().filter(e->scope.equals(e.agent())).toList():List.<WorkflowToolBodyLedger.Event>of();
            var observations=owner?allObservations.stream().filter(o->scope.equals(o.identity())).toList():List.<WorkflowAgentMetrics.Observation>of();
            String state=!owner?"UNKNOWN_OWNER_MISMATCH"
                    :ledger.failedWrites()!=0||ledger.pendingBodies()!=0||!ledger.evidenceState().equals("COMPLETE_LOCAL_WITNESS")||agentLost!=0?"UNKNOWN_BUFFER_OR_PENDING"
                    :!completeBodies(events)?"UNKNOWN_TOOL_BODY_WITNESS"
                    :observations.size()!=1||observations.get(0).start()==null||observations.get(0).end()==null
                        ||observations.get(0).nativeReason()==null||observations.get(0).end()<observations.get(0).start()
                        ||observations.get(0).reason()!=null?"UNKNOWN_NATIVE_BOUNDARY"
                    :"CAPTURED_BOUNDED_LOCAL_WITNESS_NOT_ACCEPTANCE";
            var payload=new LinkedHashMap<String,Object>();payload.put("schemaVersion",VERSION);payload.put("runId",runId);
            payload.put("exportedAtUtc",Instant.now().toString());payload.put("state",state);
            payload.put("sessionId",session);payload.put("inputTurnId",turn);payload.put("agent",identity(scope));
            var trace=Span.fromContext(request.observationContext()).getSpanContext();payload.put("traceId",trace.isValid()?trace.getTraceId():null);
            payload.put("sourceClock","Original System.nanoTime captures; exportedAtUtc is export time, not reconstructed event time");
            payload.put("toolBodyEvents",events.stream().map(WorkflowNativeEvidenceExporter::body).toList());
            payload.put("agentNativeBoundaryObservations",observations.stream().map(WorkflowNativeEvidenceExporter::agent).toList());
            payload.put("ledgerGlobalEvidenceState",ledger.evidenceState());payload.put("ledgerGlobalFailedWrites",ledger.failedWrites());
            payload.put("ledgerGlobalPendingBodies",ledger.pendingBodies());payload.put("ledgerGlobalEventCount",allEvents.size());payload.put("sourceBufferCapacity",2048);
            payload.put("agentGlobalLostObservations",agentLost);payload.put("agentGlobalObservationCount",allObservations.size());
            payload.put("priorExportFailures",failures.get());payload.put("formalVerdict","NOT_ALTERED");
            byte[] bytes=mapper.writeValueAsBytes(payload);
            if(bytes.length>1048576)throw new IllegalArgumentException("NATIVE_EVIDENCE_SIZE_LIMIT");
            String execution=scope==null?turn:safe(scope.executionId());
            Files.write(directory.resolve("execution-"+execution+".json"),bytes,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
            exports.incrementAndGet();lastState=state;
        }catch(Exception failure){failures.incrementAndGet();lastState="UNKNOWN_EXPORT_FAILURE";} // No message, retry or business substitution.
    }
}
