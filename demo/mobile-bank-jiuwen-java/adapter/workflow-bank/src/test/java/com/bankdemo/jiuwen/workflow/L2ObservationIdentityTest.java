package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.TrustedExecution;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.*;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class L2ObservationIdentityTest {
    @TempDir Path temp;
    @Test void bothUnderstandingGraphsKeepIdentityAndActualMetricParentAcrossWorker() throws Exception {
        List<SpanData> spans=Collections.synchronizedList(new ArrayList<>());
        SpanExporter exporter=new SpanExporter() {
            public CompletableResultCode export(Collection<SpanData> rows) { spans.addAll(rows); return CompletableResultCode.ofSuccess(); }
            public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
            public CompletableResultCode shutdown() { return CompletableResultCode.ofSuccess(); }
        };
        var captured=new AtomicReference<TrustedExecution.P05RequestContext>();
        Model model=mock(Model.class,CALLS_REAL_METHODS);
        doAnswer(call -> {
            captured.set(TrustedExecution.currentP05Request());
            String prompt=((List<BaseMessage>)call.getArgument(0)).get(0).getContentAsString();
            String json=prompt.contains("理财筛选")
                    ? "{\"risk\":null,\"productType\":null,\"focusArea\":null,\"question\":\"您想了解哪方面的产品？\"}"
                    : "{\"intent\":\"TRANSFER\",\"recipient\":null,\"amount\":null,\"amountPresent\":false,\"question\":\"请问您要转给谁？\"}";
            var usage = new UsageMetadata();
            if (!prompt.contains("理财筛选")) usage.setProviderTokenUsage(
                    new UsageMetadata.ProviderTokenUsage("fixture-version","fixture-response","PRESENT",12L,"MISSING",null));
            return CompletableFuture.completedFuture(AssistantMessage.builder().content(json).usageMetadata(usage).build());
        }).when(model).invoke(org.mockito.ArgumentMatchers.<List<BaseMessage>>any(),any());
        String traceId;
        try (var tracer=ObservedGraphTracer.withExporter(exporter,"l2-test",1.0);
             var pipeline=new WorkflowBankPipeline(temp.resolve("graph.db"),new GraphPublisher((path,body)->GraphReplies.reply(path,body,200),"bank","owner"),WorkflowBankSessions::newSession,tracer)) {
            var root=tracer.inputSpan("l2-session"); traceId=root.getSpanContext().getTraceId();
            var request=new WorkflowRequestContext("bank","owner","l2-session","l2-turn",Context.root().with(root));
            var host=new WorkflowAgentHost(pipeline,new WorkflowPlanCompiler(BankWorkflowTools::resolve,BankWorkflowPlans::require),()->model,tracer);
            var parent=new TrustedExecution.P05RequestContext("l2-session","l2-turn","actual-request",traceId);
            try (var binding=TrustedExecution.bindP05Request(parent)) {
                host.understandTransfer("我想转账 联系电话13812345678","NONE",request); assertSame(parent,captured.get());
                host.understandWealth("看看有什么理财产品",request); assertSame(parent,captured.get());
            }
            assertNull(TrustedExecution.currentP05Request()); root.end();
        }
        var models=spans.stream().filter(s->s.getName().endsWith("understanding.model")).toList();
        assertEquals(2,models.size());
        for(var span:models) {
            assertEquals(traceId,span.getTraceId());
            assertEquals("l2-session",span.getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey("session.id")));
            assertEquals("l2-turn",span.getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey("input.turn.id")));
            assertTrue(spans.stream().anyMatch(p->p.getSpanId().equals(span.getParentSpanId()) && p.getName().contains("understand")));
            String prompt = span.getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey("ai.io.prompt"));
            assertNotNull(prompt);
            assertFalse(prompt.contains("13812345678"));
            assertNotNull(span.getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey("ai.io.response")));
            assertNull(span.getAttributes().get(io.opentelemetry.api.common.AttributeKey.longKey("gen_ai.usage.output_tokens")));
            if (span.getName().contains("transfer")) {
                assertEquals(12L,span.getAttributes().get(io.opentelemetry.api.common.AttributeKey.longKey("gen_ai.usage.input_tokens")));
                assertTrue(prompt.contains("138****5678"));
            } else assertNull(span.getAttributes().get(io.opentelemetry.api.common.AttributeKey.longKey("gen_ai.usage.input_tokens")));
        }
        verify(model,times(2)).invoke(org.mockito.ArgumentMatchers.<List<BaseMessage>>any(),any());
    }
}
