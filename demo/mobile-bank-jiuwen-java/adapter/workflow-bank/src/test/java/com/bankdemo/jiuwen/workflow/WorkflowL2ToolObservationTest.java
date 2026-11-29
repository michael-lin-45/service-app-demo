package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.OtelNativeExecutionMeter;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowL2ToolObservationTest {
    @TempDir Path temp;
    private ToolCard card(String name) {
        return ToolCard.builder().id(name).name(name).inputParams(Map.of("type","object",
                "properties",Map.of("requiredValue",Map.of("type","string")),"required",List.of("requiredValue"))).build();
    }
    private WorkflowToolExecutionContext.Frame frame() {
        return new WorkflowToolExecutionContext.Frame(new WorkflowRunScope("test-run",null,"bank","owner","session","turn",null),"tool","test-execution");
    }
    private long count(InMemoryMetricReader reader) {
        return reader.collectAllMetrics().stream().filter(m->m.getName().equals(OtelNativeExecutionMeter.TOOL_COUNT_NAME))
                .flatMap(m->m.getLongSumData().getPoints().stream()).mapToLong(p->p.getValue()).sum();
    }
    @Test void countsOnlyRealValidatedBodiesAndDoesNotDoubleWrap() throws Exception {
        var reader=InMemoryMetricReader.create();
        try(var provider=SdkMeterProvider.builder().registerMetricReader(reader).build()) {
            var observer=new WorkflowToolBodyObservation(provider.get("test").counterBuilder(OtelNativeExecutionMeter.TOOL_COUNT_NAME).setUnit("{call}").build(),()->true);
            var calls=new AtomicInteger();
            Tool wrapped=observer.wrap(new LocalFunction(card("execute_transfer"),args->{calls.incrementAndGet();return "original";}));
            assertSame(wrapped,observer.wrap(wrapped));
            var f=frame();
            try(var binding=WorkflowToolExecutionContext.bind(f.scope(),f.nodeId(),f.nodeExecutionId())) {
                assertThrows(Exception.class,()->wrapped.invoke(Map.of()));
                assertEquals(0,count(reader));assertTrue(observer.events().isEmpty());
                assertEquals("original",wrapped.invoke(Map.of("requiredValue","ok")));
            }
            assertNull(WorkflowToolExecutionContext.current());assertEquals(1,calls.get());assertEquals(1,count(reader));
            assertEquals(List.of("ENTER","RETURN"),observer.events().stream().map(WorkflowToolBodyObservation.Event::phase).toList());
            assertEquals("test-execution",observer.events().get(1).execution().nodeExecutionId());
        }
    }
    @Test void errorAndObserverFailurePreserveBusinessThrowable() throws Exception {
        var counter=mock(io.opentelemetry.api.metrics.LongCounter.class);
        doThrow(new AssertionError("observation only")).when(counter).add(anyLong(),any(io.opentelemetry.api.common.Attributes.class));
        var observer=new WorkflowToolBodyObservation(counter,()->true);
        var actual=new AssertionError("actual body");
        Tool wrapped=observer.wrap(new LocalFunction(card("recommend_wealth"),args->{throw actual;}));
        var f=frame();
        try(var binding=WorkflowToolExecutionContext.bind(f.scope(),f.nodeId(),f.nodeExecutionId())) {
            assertSame(actual,assertThrows(AssertionError.class,()->wrapped.invoke(Map.of("requiredValue","ok"))));
        }
        assertEquals(1,observer.events().stream().filter(e->e.phase().equals("THROW")).count());
        assertEquals("ERROR",observer.events().get(1).errorCategory());assertEquals(1,observer.lostObservations());
    }
    @Test void asynchronousTerminalCountsAtCompletionWithCapturedActualFrame() throws Exception {
        var reader=InMemoryMetricReader.create();
        try(var provider=SdkMeterProvider.builder().registerMetricReader(reader).build()) {
            var observer=new WorkflowToolBodyObservation(provider.get("test").counterBuilder(OtelNativeExecutionMeter.TOOL_COUNT_NAME).build(),()->true);
            var future=new CompletableFuture<Object>();
            var wrapped=observer.wrap(new LocalFunction(card("recommend_wealth"),args->future));
            var f=frame();
            var task=CompletableFuture.supplyAsync(()->{
                try(var binding=WorkflowToolExecutionContext.bind(f.scope(),f.nodeId(),f.nodeExecutionId())) {
                    return wrapped.invoke(Map.of("requiredValue","ok"));
                } catch(Exception e){throw new RuntimeException(e);}
            });
            for(int i=0;i<100 && observer.events().isEmpty();i++) Thread.sleep(10);
            assertEquals(0,count(reader));
            future.complete("async-original");assertEquals("async-original",task.get(5,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1,count(reader));assertEquals("test-execution",observer.events().get(1).execution().nodeExecutionId());
        }
    }
    @Test void realCoreTransferNodeBindsItsActualRunAndExecution() throws Exception {
        var reader=InMemoryMetricReader.create();
        var spans=java.util.Collections.synchronizedList(new ArrayList<io.opentelemetry.sdk.trace.data.SpanData>());
        var exporter=new io.opentelemetry.sdk.trace.export.SpanExporter() {
            public io.opentelemetry.sdk.common.CompletableResultCode export(Collection<io.opentelemetry.sdk.trace.data.SpanData> values) { spans.addAll(values);return io.opentelemetry.sdk.common.CompletableResultCode.ofSuccess(); }
            public io.opentelemetry.sdk.common.CompletableResultCode flush() {return io.opentelemetry.sdk.common.CompletableResultCode.ofSuccess();}
            public io.opentelemetry.sdk.common.CompletableResultCode shutdown() {return io.opentelemetry.sdk.common.CompletableResultCode.ofSuccess();}
        };
        try(var provider=SdkMeterProvider.builder().registerMetricReader(reader).build();
            var tracer=ObservedGraphTracer.withExporter(exporter,"test",1.0);
            var pipeline=new WorkflowBankPipeline(temp.resolve("transfer.db"),new GraphPublisher((path,body)->GraphReplies.reply(path,body,200),"bank","owner"),WorkflowBankSessions::newSession,tracer)) {
            var observer=new WorkflowToolBodyObservation(provider.get("test").counterBuilder(OtelNativeExecutionMeter.TOOL_COUNT_NAME).build(),()->true);
            var original=com.openjiuwen.example.bankintent.agent.BankTools.transfer();
            var calls=new AtomicInteger();
            var compiler=new WorkflowPlanCompiler(name->new LocalFunction(original.getCard(),args->{
                calls.incrementAndGet();return Map.of("handledBy","transfer-agent","status","COMPLETED","recipient","fixture-recipient","amount","1","currency","CNY","transferId","fixture-only");
            })).withObservedTools(observer);
            var result=pipeline.handle(compiler,BankWorkflowPlans.require(BankWorkflowPlans.TRANSFER),Map.of("recipient","fixture-recipient","amount","1"),
                    new WorkflowRequestContext("bank","owner","actual-session","actual-turn",io.opentelemetry.context.Context.root()));
            assertEquals(1,calls.get());assertEquals(1,count(reader));
            var terminal=observer.events().get(1);
            assertEquals(result.runId(),terminal.execution().scope().runId());
            assertEquals("execute_transfer",terminal.execution().nodeId());
            assertTrue(terminal.execution().nodeExecutionId().startsWith("wfexec-"));
            assertEquals("actual-turn",terminal.execution().scope().inputTurnId());
            assertNull(WorkflowToolExecutionContext.current());
        }
        var node=spans.stream().filter(s->s.getName().equals("graph.node.execute_transfer")).findFirst().orElseThrow();
        assertEquals(WorkflowToolBodyObservation.SOURCE,node.getAttributes().get(AttributeKey.stringKey("bank.workflow.tool.body.source")));
        assertEquals("RETURN",node.getAttributes().get(AttributeKey.stringKey("bank.workflow.tool.body.terminal")));
        assertNotNull(node.getAttributes().get(AttributeKey.stringKey("bank.workflow.tool.body.id")));
    }
    @Test void nonBusinessToolAndDisabledRecordingDoNotCreateToolSamples() throws Exception {
        var reader=InMemoryMetricReader.create();
        try(var provider=SdkMeterProvider.builder().registerMetricReader(reader).build()) {
            var observer=new WorkflowToolBodyObservation(provider.get("test").counterBuilder(OtelNativeExecutionMeter.TOOL_COUNT_NAME).build(),()->false);
            var understanding=new LocalFunction(card("understand_bank_request"),args->"model");
            assertSame(understanding,observer.wrap(understanding));
            var wrapped=observer.wrap(new LocalFunction(card("execute_transfer"),args->"original"));
            var f=frame();
            try(var binding=WorkflowToolExecutionContext.bind(f.scope(),f.nodeId(),f.nodeExecutionId())) { assertEquals("original",wrapped.invoke(Map.of("requiredValue","ok"))); }
            assertEquals(0,count(reader));assertEquals(2,observer.events().size());
        }
    }

    @Test void fatalNodeBodyStillRecordsActualFailedExecutionAndReleasesContext() {
        var scope=new WorkflowRunScope("failed-run",null,"bank","owner","session","turn",null);
        var evidence=new ArrayList<ObservedWorkflowNode.NodeEvidence>();
        var delegate=new com.openjiuwen.core.workflow.WorkflowComponent<Object,Object>() {
            @Override public Object invoke(Object inputs,com.openjiuwen.core.session.NodeSessionApi session,com.openjiuwen.core.context.ModelContext context) { throw new AssertionError("fixture-node-error"); }
        };
        var registry=new EdgeTransferRegistry();
        var node=new ObservedWorkflowNode(scope,registry,"execute_transfer",WorkflowPlan.Kind.TOOL,delegate,List.of(),evidence,new ArrayList<>());
        assertThrows(Throwable.class,()->node.onInvoke(Map.of(),WorkflowBankSessions.newSession()));
        assertEquals(1,evidence.size());assertFalse(evidence.get(0).success());
        assertEquals("execute_transfer",evidence.get(0).nodeId());
        assertNull(WorkflowToolExecutionContext.current());
    }
}
