package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.TrustedExecution;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.*;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class NestedRunLeaseTest {
    @TempDir Path temp;
    static String state(SpanData s) { return s.getAttributes().get(AttributeKey.stringKey("graph.run.state")); }
    final class Fixture implements AutoCloseable {
        final NestedRunLifecycleTest.Capture capture = new NestedRunLifecycleTest.Capture();
        final SdkTracerProvider provider = SdkTracerProvider.builder().addSpanProcessor(capture).build();
        final ObservedGraphTracer tracer = ObservedGraphTracer.forProvider(provider);
        final Span root = tracer.inputSpan("lease-component");
        final WorkflowRunScope parent = new WorkflowRunScope("parent",null,"bank","owner","lease-component","turn",root.getSpanContext().getTraceId());
        final WorkflowRunScope child = parent.child("child");
        final WorkflowPlan childPlan = NestedRunLifecycleTest.leaf();
        final WorkflowPlan parentPlan = NestedRunLifecycleTest.parent("component.parent",childPlan.graphId());
        final ObservedGraphTracer.ExecutionTrace trace = tracer.executionTrace(new WorkflowRequestContext("bank","owner",parent.sessionId(),parent.inputTurnId(),OwnedSpanContexts.with(Context.root(),root)),Map.of(
                parent.runId(),new WorkflowPlanCompiler.RunDefinition(parentPlan,parent,null),
                child.runId(),new WorkflowPlanCompiler.RunDefinition(childPlan,child,"child")));
        final WorkflowExecutionObserver.Observation parentNode = trace.start(parent,"child","parent-exec");
        void childNode(String node, boolean success) { var o=trace.start(child,node,"exec-"+node);o.finish(success);o.close(); }
        SpanData childSpan() { return capture.spans.stream().filter(s->"child".equals(s.getAttributes().get(AttributeKey.stringKey("graph.run.id"))) && s.getName().equals("graph.run")).findFirst().orElseThrow(); }
        public void close() {
            parentNode.finish(true);parentNode.close();trace.finish(Map.of(parent.runId(),true,child.runId(),true));root.end();provider.close();
        }
    }
    @Test void missingChildEndIsUnknownAndDuplicateCannotUpgrade() {
        try(var f=new Fixture()) {
            f.childNode("body",true);
            var otherEnd=f.trace.start(f.parent,"end","other-run-end");otherEnd.finish(true);otherEnd.close();
            f.trace.childReturned(f.parent,"child",null,false);
            assertEquals("UNKNOWN",state(f.childSpan()));
            f.trace.childReturned(f.parent,"child",new IllegalStateException("later"),false);
            f.trace.finish(Map.of("parent",true,"child",true));assertEquals("UNKNOWN",state(f.childSpan()));
        }
    }
    @Test void foreignInputOrRunCannotClaimChild() {
        try(var f=new Fixture()) {
            f.childNode("end",true);
            var foreign=new WorkflowRunScope(f.parent.runId(),null,"bank","owner","other-session","turn",f.parent.traceId());
            f.trace.childReturned(foreign,"child",null,false);
            f.trace.childReturned(f.parent,"other-node",null,false);
            assertTrue(f.capture.spans.stream().noneMatch(s->s.getName().equals("graph.run")));
            f.trace.childReturned(f.parent,"child",null,false);assertEquals("COMPLETED",state(f.childSpan()));
            long end=f.childSpan().getEndEpochNanos();
            f.trace.childReturned(f.parent,"child",new CancellationException(),true);f.trace.finish(Map.of("child",false));
            assertEquals("COMPLETED",state(f.childSpan()));assertEquals(end,f.childSpan().getEndEpochNanos());
            assertEquals(1,f.capture.spans.stream().filter(s->s.getSpanId().equals(f.childSpan().getSpanId())).count());
        }
    }
    @Test void outerFallbackDoesNotInventChildCompletion() {
        try(var f=new Fixture()) {
            f.childNode("end",true);f.trace.finish(Map.of("child",true,"parent",true));
            assertEquals("UNKNOWN",state(f.childSpan()));
            assertEquals("OUTER_FINISH_FALLBACK_V1",f.childSpan().getAttributes().get(AttributeKey.stringKey("graph.run.lifecycle.source")));
        }
    }
    @Test void explicitRootOutcomePreservesLegacyPolicyDespiteHandledNodeFailure() {
        try(var f=new Fixture()) {
            f.parentNode.finish(false);f.parentNode.close();
            f.trace.finish(Map.of("parent",true));
            var rootRun=f.capture.spans.stream().filter(s->s.getName().equals("graph.run")).findFirst().orElseThrow();
            assertEquals("COMPLETED",state(rootRun));assertEquals(StatusCode.OK,rootRun.getStatus().getStatusCode());
            assertTrue(f.capture.spans.stream().anyMatch(s->s.getName().equals("graph.node.child") && s.getStatus().getStatusCode()==StatusCode.ERROR));
        }
    }
    @Test void closedChildLateEntryExecutesDelegateWithoutReusingRunOrSource() throws Exception {
        try(var f=new Fixture()) {
            f.childNode("end",true);f.trace.childReturned(f.parent,"child",null,false);
            long end=f.childSpan().getEndEpochNanos();int before=f.capture.spans.size();
            var foreignP05=new TrustedExecution.P05RequestContext("foreign","foreign","foreign","foreign");
            var foreignAgent=new TrustedExecution.AgentExecutionIdentity("foreign","foreign","foreign","foreign");
            var context=Context.current();var executions=new java.util.concurrent.atomic.AtomicInteger();
            var result=Map.of("result","actual late delegate");
            var delegate=new com.openjiuwen.core.workflow.WorkflowComponent<Object,Object>() {
                public Object onInvoke(Object input,com.openjiuwen.core.session.BaseSession session,Object... kwargs) {
                    executions.incrementAndGet();assertFalse(Span.current().getSpanContext().isValid());
                    assertNull(TrustedExecution.currentP05Request().requestId());assertNull(TrustedExecution.currentAgent().executionId());
                    assertFalse(WorkflowToolExecutionContext.writableSpan().getSpanContext().isValid());return result;
                }
            };
            var late=new ObservedWorkflowNode(f.child,new EdgeTransferRegistry(),"body",WorkflowPlan.Kind.TRANSFORM,delegate,List.of(),null,null,f.trace);
            try(var p=TrustedExecution.bindP05Request(foreignP05);var a=TrustedExecution.bindAgent(foreignAgent)) {
                assertSame(result,late.onInvoke(Map.of(),WorkflowBankSessions.newSession()));
                assertSame(context,Context.current());assertEquals(foreignP05,TrustedExecution.currentP05Request());assertEquals(foreignAgent,TrustedExecution.currentAgent());
            }
            assertEquals(1,executions.get());assertEquals(before,f.capture.spans.size());
            f.trace.childReturned(f.parent,"child",new IllegalStateException("late source"),false);
            assertEquals(end,f.childSpan().getEndEpochNanos());assertEquals("COMPLETED",state(f.childSpan()));
        }
    }
    @Test void firstChildEntryAfterDelegateReturnsKeepsBusinessResultAndAddsNoSpan() {
        try (var f = new Fixture()) {
            f.trace.childReturned(f.parent, "child", new CancellationException("delegate cancelled"), true);
            f.parentNode.finish(false);
            f.parentNode.close();
            int before = f.capture.spans.size();
            var caller = Context.current();
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            var result = Map.of("result", "late business result");
            var delegate = new com.openjiuwen.core.workflow.WorkflowComponent<Object, Object>() {
                public Object onInvoke(Object input, com.openjiuwen.core.session.BaseSession session, Object... kwargs) {
                    calls.incrementAndGet();
                    assertFalse(WorkflowToolExecutionContext.writableSpan().getSpanContext().isValid());
                    return result;
                }
            };
            var node = new ObservedWorkflowNode(f.child, new EdgeTransferRegistry(), "body",
                    WorkflowPlan.Kind.TRANSFORM, delegate, List.of(), null, null, f.trace);

            assertSame(result, node.onInvoke(Map.of(), WorkflowBankSessions.newSession()));
            assertEquals(1, calls.get());
            assertSame(caller, Context.current());
            assertEquals(before, f.capture.spans.size());
            f.trace.finish(Map.of("parent", false));
            assertTrue(f.capture.spans.stream().noneMatch(span -> "child".equals(
                    span.getAttributes().get(AttributeKey.stringKey("graph.run.id")))));
        }
    }

    @Test void childWithoutAnEntryAtOuterFinishRemainsUnobserved() {
        try (var f = new Fixture()) {
            f.parentNode.finish(false);
            f.parentNode.close();
            f.trace.finish(Map.of("parent", false));
            int before = f.capture.spans.size();

            var node = f.trace.start(f.child, "start", "late-first-exec");
            try {
                assertFalse(node.writableSpan().getSpanContext().isValid());
                node.finish(true);
            } finally {
                node.close();
            }
            assertEquals(before, f.capture.spans.size());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void childTerminalOutcomeIncludesActiveNodeThatEndsAfterDelegateReturn(boolean succeeds) {
        try (var f = new Fixture()) {
            var finalNode = f.trace.start(f.child, "end", "child-end");
            try {
                f.trace.childReturned(f.parent, "child", null, false);
                assertTrue(f.capture.spans.isEmpty());
                finalNode.finish(succeeds);
            } finally {
                finalNode.close();
            }

            f.parentNode.finish(succeeds);
            f.parentNode.close();
            assertEquals(succeeds ? "COMPLETED" : "FAILED", state(f.childSpan()));
            var parent = f.capture.spans.stream().filter(span -> span.getName().equals("graph.node.child"))
                    .findFirst().orElseThrow();
            assertTrue(f.childSpan().getEndEpochNanos() <= parent.getEndEpochNanos());
            assertTrue(f.capture.order.get(f.childSpan().getSpanId()) < f.capture.order.get(parent.getSpanId()));
        }
    }

    @Test void closedRootLateEntryAlsoAddsNoSpan() {
        try(var f=new Fixture()) {
            f.parentNode.finish(true);f.parentNode.close();f.trace.finish(Map.of("parent",true));
            int before=f.capture.spans.size();var context=Context.current();
            var late=f.trace.start(f.parent,"end","late-root-exec");
            try { assertFalse(late.writableSpan().getSpanContext().isValid());late.finish(true); }
            finally { late.close(); }
            assertSame(context,Context.current());assertEquals(before,f.capture.spans.size());
        }
    }
    @Test void observationFailureCannotReplaceDelegateResultOrCause() {
        var scope=WorkflowRunScope.minimal("callback-failure");
        var marker=new IllegalStateException("REAL_CHILD_FAILURE");
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        WorkflowExecutionObserver broken=new WorkflowExecutionObserver() {
            public Observation start(WorkflowRunScope s,String n,String e) { return NONE.start(s,n,e); }
            public void childReturned(WorkflowRunScope s,String n,Throwable t,boolean c) { calls.incrementAndGet();throw new IllegalStateException("OBSERVATION_FAILURE"); }
        };
        var bad=new com.openjiuwen.core.workflow.WorkflowComponent<Object,Object>() {
            public Object onInvoke(Object input,com.openjiuwen.core.session.BaseSession session,Object... kwargs) { throw marker; }
        };
        var failed=new ObservedWorkflowNode(scope,new EdgeTransferRegistry(),"child",WorkflowPlan.Kind.SUB_WORKFLOW,bad,List.of(),null,null,broken);
        assertSame(marker,assertThrows(IllegalStateException.class,()->failed.onInvoke(Map.of(),WorkflowBankSessions.newSession())));
        var result=Map.of("result","real child result");
        var good=new com.openjiuwen.core.workflow.WorkflowComponent<Object,Object>() {
            public Object onInvoke(Object input,com.openjiuwen.core.session.BaseSession session,Object... kwargs) { return result; }
        };
        var successful=new ObservedWorkflowNode(scope,new EdgeTransferRegistry(),"child",WorkflowPlan.Kind.SUB_WORKFLOW,good,List.of(),null,null,broken);
        assertSame(result,successful.onInvoke(Map.of(),WorkflowBankSessions.newSession()));assertEquals(2,calls.get());
    }
    @Test void activeWorkerDefersEndAndRestoresForeignContext() throws Exception {
        var ready=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var f=new Fixture()) {
            var failure=new java.util.concurrent.atomic.AtomicReference<Throwable>();
            var worker=new Thread(()->{
                var foreignP05=new TrustedExecution.P05RequestContext("foreign","foreign","foreign","foreign");
                var foreignAgent=new TrustedExecution.AgentExecutionIdentity("foreign","foreign","foreign","foreign");
                var context=Context.current();
                try(var p=TrustedExecution.bindP05Request(foreignP05);var a=TrustedExecution.bindAgent(foreignAgent)) {
                    var o=f.trace.start(f.child,"body","active-body");ready.countDown();
                    try { assertTrue(release.await(3,TimeUnit.SECONDS));o.finish(false); }
                    finally { o.close(); }
                    assertSame(context,Context.current());assertEquals(foreignP05,TrustedExecution.currentP05Request());assertEquals(foreignAgent,TrustedExecution.currentAgent());
                } catch(Throwable t) { failure.set(t); }
            });worker.start();assertTrue(ready.await(3,TimeUnit.SECONDS));
            f.trace.childReturned(f.parent,"child",new CancellationException("actual component signal"),true);
            f.parentNode.finish(false);f.parentNode.close();f.trace.finish(Map.of("parent",false,"child",true));
            assertTrue(f.capture.spans.isEmpty(),"no active child/run/parent may end early");
            release.countDown();worker.join(4000);assertFalse(worker.isAlive());if(failure.get()!=null)throw new AssertionError(failure.get());
            var child=f.childSpan();assertEquals("CANCELLED",state(child));
            var parent=f.capture.spans.stream().filter(s->s.getName().equals("graph.node.child")).findFirst().orElseThrow();
            assertTrue(child.getEndEpochNanos()<=parent.getEndEpochNanos());
            var raw=new ArrayList<Map<String,Object>>();
            for(var s:f.capture.spans)raw.add(Map.of("name",s.getName(),"spanId",s.getSpanId(),"parentSpanId",s.getParentSpanId(),"startEpochNanos",Long.toString(s.getStartEpochNanos()),"endEpochNanos",Long.toString(s.getEndEpochNanos())));
            Files.writeString(temp.resolve("active-worker-spans.json"),new com.fasterxml.jackson.databind.ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(raw));
        } finally { release.countDown(); }
    }
}
