package com.bankdemo.jiuwen.workflow;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

/** Actual SDK log records, local deterministic inputs; no exporter network or model calls. */
public final class WorkflowTurnLogSessionProbe {
    private static final List<String> PASSED = new ArrayList<>();
    private static final String SYSTEM = WorkflowBankApplication.SYSTEM_KEY;
    private static final String PRODUCER = WorkflowBankApplication.PRODUCER;
    private static final class Env implements AutoCloseable {
        final List<LogRecordData> records = Collections.synchronizedList(new ArrayList<>());
        final SdkLoggerProvider logs = SdkLoggerProvider.builder().addLogRecordProcessor(
                SimpleLogRecordProcessor.create(new LogRecordExporter() {
                    public CompletableResultCode export(Collection<LogRecordData> values) {
                        records.addAll(values); return CompletableResultCode.ofSuccess();
                    }
                    public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
                    public CompletableResultCode shutdown() { return CompletableResultCode.ofSuccess(); }
                })).build();
        final SdkTracerProvider traces = SdkTracerProvider.builder().setSampler(Sampler.alwaysOn()).build();
        final WorkflowTurnLog observer = new WorkflowTurnLog(logs, PRODUCER);
        Span root(String name) { return traces.get("log-session-probe").spanBuilder(name).setParent(Context.root()).startSpan(); }
        public void close() { logs.close(); traces.close(); }
    }
    private static String id() { return UUID.randomUUID().toString(); }
    private static WorkflowRequestContext request(Span root, String session, String turn) {
        return new WorkflowRequestContext(SYSTEM, PRODUCER, session, turn, Context.root().with(root));
    }
    private static String attr(LogRecordData record, String key) {
        return record.getAttributes().get(AttributeKey.stringKey(key));
    }
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static void triple(LogRecordData record, Span root, String session, String turn, String req) {
        check(record.getSpanContext().equals(root.getSpanContext()), "actual root context");
        check(session.equals(attr(record,"session.id")), "same admitted session");
        check(turn.equals(attr(record,"turn.id")) && req.equals(attr(record,"request.id")), "same input ids");
        check(SYSTEM.equals(attr(record,"system.key")) && PRODUCER.equals(attr(record,"producer")), "source domain tuple");
        check(record.getAttributes().size()==5, "only five governed scalar attributes");
        check("workflow.turn.observed".equals(record.getEventName()) &&
                "workflow.turn.observed".equals(record.getBodyValue().asString()), "unchanged content-free event");
    }
    private static void sameSessionTwoTurns() {
        try (var env = new Env()) {
            Span first=env.root("first"), second=env.root("second");
            try {
                String session="sb675aad0f5f3", t1=id(), t2=id(), r1=id(), r2=id();
                env.observer.observed(first,request(first,session,t1),r1);
                env.observer.observed(second,request(second,session,t2),r2);
                check(env.records.size()==2,"two actual log records");
                triple(env.records.get(0),first,session,t1,r1);
                triple(env.records.get(1),second,session,t2,r2);
                check(!first.getSpanContext().getTraceId().equals(second.getSpanContext().getTraceId()),"different actual turn traces");
            } finally { first.end(); second.end(); }
        }
    }
    private static void concurrentExplicitContexts() throws Exception {
        try (var env = new Env()) {
            var gate=new CyclicBarrier(2); var pool=Executors.newFixedThreadPool(2);
            Span a=env.root("concurrent-a"), b=env.root("concurrent-b"), poison=env.root("unrelated-ambient");
            String[] sessions={"sb_a","sb_b"}, turns={id(),id()}, requests={id(),id()}; Span[] roots={a,b};
            try {
                List<Future<?>> work=new ArrayList<>();
                for(int i=0;i<2;i++) { final int n=i;
                    work.add(pool.submit(() -> {
                        try(var unrelated=Context.root().with(poison).makeCurrent()) {
                            var input=request(roots[n],sessions[n],turns[n]); gate.await(3,TimeUnit.SECONDS);
                            env.observer.observed(roots[n],input,requests[n]);
                            check(Span.current().getSpanContext().equals(poison.getSpanContext()),"ambient scope restored/unmodified");
                        } catch(Exception e) { throw new RuntimeException(e); }
                    }));
                }
                for(var future:work)future.get(5,TimeUnit.SECONDS);
                check(env.records.size()==2,"two concurrent actual records");
                for(int i=0;i<2;i++) { final int n=i;
                    var record=env.records.stream().filter(x->sessions[n].equals(attr(x,"session.id"))).findFirst().orElseThrow();
                    triple(record,roots[i],sessions[i],turns[i],requests[i]);
                }
            } finally {
                pool.shutdownNow();check(pool.awaitTermination(3,TimeUnit.SECONDS),"workers stopped");a.end();b.end();poison.end();
            }
        }
    }
    private static void sourceConflicts() {
        try(var env=new Env()) {
            Span a=env.root("source-a"),b=env.root("source-b");
            try {
                String turn=id(), req=id();
                env.observer.observed(a,request(b,"sb_other_root",turn),req);
                env.observer.observed(a,new WorkflowRequestContext("wrong-system",PRODUCER,"sb_a",turn,Context.root().with(a)),req);
                env.observer.observed(a,new WorkflowRequestContext(SYSTEM,"wrong-producer","sb_a",turn,Context.root().with(a)),req);
                env.observer.observed(a,(WorkflowRequestContext)null,req);
                env.observer.observed(a,new WorkflowRequestContext(SYSTEM,PRODUCER,"sb_a",turn,Context.root()),req);
                check(env.records.isEmpty(),"no conflicted input emits trusted session or trace binding");
                env.observer.observed(a,turn,req);
                check(env.records.size()==1,"legacy real trace log remains available");
                check(attr(env.records.get(0),"session.id")==null,"legacy path does not invent a session");
            } finally {a.end();b.end();}
        }
    }
    private static void unsafeSessionValues() {
        try(var env=new Env()) {
            Span root=env.root("unsafe");
            try {
                for(String session:List.of("bad\nvalue","bad value","bad/value","sk-123456789abc","13812345678","1234567890123456","a".repeat(129))) {
                    env.observer.observed(root,request(root,session,id()),id());
                }
                check(env.records.isEmpty(),"unsafe/control/PII/secret/overlength withheld without replacement");
                for(String session:List.of("sb675aad0f5f3","safe_session:a.b-01","a".repeat(128))) {
                    env.observer.observed(root,request(root,session,id()),id());
                }
                check(env.records.size()==3,"safe opaque non-UUID session and boundary accepted");
            } finally {root.end();}
        }
    }
    private static void invalidRootAndRequest() {
        try(var env=new Env();var dropped=SdkTracerProvider.builder().setSampler(Sampler.alwaysOff()).build()) {
            Span root=env.root("valid"),unsampled=dropped.get("drop").spanBuilder("unsampled").setParent(Context.root()).startSpan();
            try {
                env.observer.observed(Span.getInvalid(),request(Span.getInvalid(),"sb_a",id()),id());
                env.observer.observed(null,request(root,"sb_a",id()),id());
                env.observer.observed(unsampled,request(unsampled,"sb_a",id()),id());
                env.observer.observed(root,request(root,"sb_a","invalid-turn"),id());
                env.observer.observed(root,request(root,"sb_a",id()),"invalid-request");
                check(env.records.isEmpty(),"no root sampling/UUID fallback");
            } finally {root.end();unsampled.end();}
        }
    }
    private static void failureDoesNotChangeBusiness() throws Exception {
        try(var env=new Env()) {
            var attempts=new AtomicInteger();
            Logger failing=(Logger)Proxy.newProxyInstance(Logger.class.getClassLoader(),new Class<?>[]{Logger.class},(proxy,method,args)->{
                attempts.incrementAndGet();throw new IllegalStateException("test-only logger fault");
            });
            var field=WorkflowTurnLog.class.getDeclaredField("logger");field.setAccessible(true);field.set(env.observer,failing);
            Span root=env.root("business-root");
            try {
                String terminal=businessTerminal(env.observer,root,request(root,"sb_failure",id()),id());
                check("BUSINESS_COMPLETE".equals(terminal)&&attempts.get()==1,"actual logger fault isolated without retry or terminal change");
                check(env.records.isEmpty(),"no fabricated receipt after logger failure");
            } finally {root.end();}
        }
    }
    private static String businessTerminal(WorkflowTurnLog observer,Span root,WorkflowRequestContext input,String request) {
        observer.observed(root,input,request);return "BUSINESS_COMPLETE";
    }
    private static void defaultOff() {
        var gate=WorkflowTurnLog.class.getAnnotation(ConditionalOnProperty.class);
        check(gate!=null && !gate.matchIfMissing() && "true".equals(gate.havingValue()) &&
                "workflow.bank.logs".equals(gate.prefix()),"existing default-off condition unchanged");
    }
    public static void main(String[] args) throws Exception {
        new WorkflowTurnLogTest().onlyValidSampledRequestEmitsTheGovernedRecord();PASSED.add("original_logger_positive_negative_and_producer_guard");
        sameSessionTwoTurns();PASSED.add("same_session_two_turns_real_log_contexts");
        concurrentExplicitContexts();PASSED.add("two_concurrent_workers_with_unrelated_ambient_context");
        sourceConflicts();PASSED.add("root_system_producer_missing_conflict_no_forgery_legacy_trace_retained");
        unsafeSessionValues();PASSED.add("unsafe_session_withheld_and_non_uuid_128_boundary");
        invalidRootAndRequest();PASSED.add("invalid_unsampled_root_and_invalid_turn_request");
        failureDoesNotChangeBusiness();PASSED.add("actual_source_logger_fault_business_unchanged_no_retry");
        defaultOff();PASSED.add("existing_default_off_condition");
        System.out.println("PASSED_COMPONENT_GROUPS="+PASSED.size());for(String item:PASSED)System.out.println("PASS "+item);
        System.out.println("SCOPE=actual_local_SDK_LogRecordData_and_worker_context_only;services=0;http=0;model=0;javaagent=NOT_RUN;runtime_log_delivery=NOT_RUN;formalDelta=0");
    }
}
