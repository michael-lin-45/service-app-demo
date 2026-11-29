package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.TrustedExecution;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.session.WorkflowCancellation;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.*;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class NestedRunLifecycleTest {
    @TempDir Path temp;
    static final class Capture implements SpanProcessor {
        final List<SpanData> spans = new CopyOnWriteArrayList<>();
        final Map<String,Long> order = new ConcurrentHashMap<>();
        final AtomicLong sequence = new AtomicLong();
        public void onStart(Context parent, ReadWriteSpan span) { }
        public void onEnd(ReadableSpan span) { spans.add(span.toSpanData()); order.put(span.getSpanContext().getSpanId(), sequence.incrementAndGet()); }
        public boolean isStartRequired() { return false; }
        public boolean isEndRequired() { return true; }
    }
    static WorkflowPlan leaf() {
        return WorkflowPlan.builder().graphId("component.leaf")
                .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START))
                .node(WorkflowPlan.toolNode("body", "component_body"))
                .node(WorkflowPlan.node("end", WorkflowPlan.Kind.END))
                .edge("start", "body").edge("body", "end").build();
    }
    static WorkflowPlan parent(String id, String child) {
        return WorkflowPlan.builder().graphId(id)
                .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START))
                .node(WorkflowPlan.subWorkflowNode("child", child))
                .node(WorkflowPlan.node("end", WorkflowPlan.Kind.END))
                .edge("start", "child").edge("child", "end").build();
    }
    List<SpanData> actualCore(String mode, int depth) throws Exception {
        var capture = new Capture();
        var cancellation = new WorkflowCancellation();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var observedIdentity = new AtomicBoolean();
        var originalContext = Context.current();
        var originalP05 = TrustedExecution.currentP05Request();
        var originalAgent = TrustedExecution.currentAgent();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(capture).build()) {
            var tracer = ObservedGraphTracer.forProvider(provider);
            String sid = "component-nested-"+UUID.randomUUID();
            var root = tracer.inputSpan(sid);
            String turn = UUID.randomUUID().toString();
            var p05 = new TrustedExecution.P05RequestContext(sid,turn,UUID.randomUUID().toString(),root.getSpanContext().getTraceId());
            var agent = new TrustedExecution.AgentExecutionIdentity("component-agent",UUID.randomUUID().toString(),p05.sessionId(),turn);
            var request = new WorkflowRequestContext("bank","owner",p05.sessionId(),turn,OwnedSpanContexts.with(Context.root(),root));
            var tool = new LocalFunction(ToolCard.builder().name("component_body").description("memory only").inputParams(Map.of()).build(), input -> {
                observedIdentity.set(p05.equals(TrustedExecution.currentP05Request()) && agent.equals(TrustedExecution.currentAgent()));
                entered.countDown();
                if (mode.equals("failure")) throw new IllegalStateException("COMPONENT_CHILD_FAILURE");
                if (mode.equals("cancel")) {
                    try { release.await(); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new CancellationException("COMPONENT_CANCELLED"); }
                }
                return Map.of("status","COMPLETED");
            });
            var middle = parent("component.middle",leaf().graphId());
            var plan = depth == 0 ? leaf() : parent("component.outer",depth == 1 ? leaf().graphId() : middle.graphId());
            var compiler = new WorkflowPlanCompiler(name -> tool,id -> id.equals(middle.graphId()) ? middle : leaf());
            var session = cancellation.attach(com.openjiuwen.core.workflow.WorkflowSessions.createWorkflowSession(p05.sessionId()));
            var canceller = mode.equals("cancel") ? new Thread(() -> {
                try { if (entered.await(3,TimeUnit.SECONDS)) cancellation.cancel(); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                finally { release.countDown(); }
            }) : null;
            if (canceller != null) canceller.start();
            try (var bound = TrustedExecution.bindP05Request(p05); var boundAgent = TrustedExecution.bindAgent(agent);
                 var pipeline = new WorkflowBankPipeline(temp.resolve(mode+depth+".db"),
                         new GraphPublisher((path,bytes) -> GraphReplies.reply(path,bytes,200),"bank","owner"),() -> session,tracer)) {
                try { pipeline.handle(compiler,plan,Map.of(),request); }
                catch (RuntimeException failure) { if (mode.equals("normal")) throw failure; }
            } finally {
                release.countDown();
                if(canceller != null) canceller.join(4000);
                cancellation.awaitQuiescence(Duration.ofSeconds(3));
                root.end();
            }
            var rows=new ArrayList<Map<String,Object>>();
            for(var s:capture.spans) {
                var attrs=new LinkedHashMap<String,Object>();s.getAttributes().forEach((k,v)->attrs.put(k.getKey(),v));
                rows.add(Map.of("name",s.getName(),"spanId",s.getSpanId(),"parentSpanId",s.getParentSpanId(),"traceId",s.getTraceId(),"startEpochNanos",Long.toString(s.getStartEpochNanos()),"endEpochNanos",Long.toString(s.getEndEpochNanos()),"endSequence",capture.order.get(s.getSpanId()),"attributes",attrs));
            }
            Files.writeString(temp.resolve("actual-spans.json"),new com.fasterxml.jackson.databind.ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(rows));
            assertTrue(observedIdentity.get(),"real Core worker P05/Agent");
            Map<String,SpanData> byId = new HashMap<>(); capture.spans.forEach(s -> byId.put(s.getSpanId(),s));
            var children = capture.spans.stream().filter(s -> s.getName().equals("graph.run") && s.getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey("graph.parent.run.id")) != null).toList();
            assertEquals(depth,children.size());
            for(var child:children) {
                var parent = byId.get(child.getParentSpanId()); assertNotNull(parent);
                assertTrue(child.getEndEpochNanos() <= parent.getEndEpochNanos(),"real child end before parent end");
                assertTrue(child.getStartEpochNanos() >= parent.getStartEpochNanos());
                assertTrue(capture.order.get(child.getSpanId()) < capture.order.get(parent.getSpanId()));
                var state=child.getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey("graph.run.state"));
                assertEquals(mode.equals("normal") ? "COMPLETED" : mode.equals("failure") ? "FAILED" : "CANCELLED", state);
                assertEquals("CHILD_DELEGATE_RETURN_V1",child.getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey("graph.run.lifecycle.source")));
            }
            return List.copyOf(capture.spans);
        } finally {
            assertSame(originalContext,Context.current()); assertEquals(originalP05,TrustedExecution.currentP05Request()); assertEquals(originalAgent,TrustedExecution.currentAgent());
        }
    }
    @Test void realCoreNestedSuccessEndsBeforeParent() throws Exception { actualCore("normal",1); }
    @Test void realCoreTwoLevelNestedSuccess() throws Exception { actualCore("normal",2); }
    @Test void realCoreNestedFailureKeepsOwnFailure() throws Exception { actualCore("failure",1); }
    @Test void realCoreTwoLevelFailure() throws Exception { actualCore("failure",2); }
    @Test void realCoreNestedCancellation() throws Exception { actualCore("cancel",1); }
    @Test void realCoreTwoLevelCancellation() throws Exception { actualCore("cancel",2); }
    @Test void plainRootRemainsCompatible() throws Exception { actualCore("normal",0); }
}
