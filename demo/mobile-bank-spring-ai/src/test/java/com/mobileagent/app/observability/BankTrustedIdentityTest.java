package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.*;
import com.mobileagent.app.controller.BankController;
import com.mobileagent.app.data.*;
import com.mobileagent.app.domain.DomainHandler;
import com.mobileagent.app.infrastructure.SseOutputAdapter;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.observability.session.*;
import com.mobileagent.app.router.domain.DomainRouter;
import com.mobileagent.app.router.registry.DomainServiceRegistry;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.Scope;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;
import java.lang.reflect.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class BankTrustedIdentityTest {
    static final String TRACE="1234567890abcdef1234567890abcdef";
    static final ObjectMapper JSON=new ObjectMapper();
    static final Map<String,Object> KNOWLEDGE=Map.of("retrievalOutcome","HIT","businessOutcome","HIT",
        "knowledgeVersion","fixture-index-v1","evidenceSource","RAG_KNOWLEDGE_BASE","references",
        List.of(Map.of("documentId","product:WLB-WJ","productCode","WLB-WJ","sourceVersion","doc-v1")));
    static Scope root(String trace){return Span.wrap(SpanContext.create(trace,"1234567890abcdef",TraceFlags.getSampled(),TraceState.getDefault())).makeCurrent();}
    static void set(Object target,String name,Object value)throws Exception{Field f=target.getClass().getDeclaredField(name);f.setAccessible(true);f.set(target,value);}
    static class Harness {
        final List<SessionEvent> events=new CopyOnWriteArrayList<>(); final AtomicInteger publishCalls=new AtomicInteger();
        final Semaphore published=new Semaphore(0);final DomainHandler handler=mock(DomainHandler.class);
        final BankController controller;final boolean fail;
        Harness(boolean fail)throws Exception{
            this.fail=fail;var router=mock(DomainRouter.class);var registry=mock(DomainServiceRegistry.class);
            when(router.route(anyString(),anyString(),anySet())).thenReturn(new DomainRouter.DomainResult("WEALTH",null,"FIXTURE"));
            when(registry.getHandler("WEALTH")).thenReturn(handler);
            var bridge=new SessionBridge(event->{publishCalls.incrementAndGet();try{if(fail)throw new IllegalStateException("DECLARED_PUBLISH_FAILURE_FIXTURE");events.add(event);}finally{published.release();}});
            var lifecycle=mock(TurnLifecycleMetrics.class);when(lifecycle.instrument(any(),any(),any(),any())).thenAnswer(i->i.getArgument(1));
            controller=new BankController(router,registry,mock(MemorySessionStateStoreAdapter.class),new SseOutputAdapter(JSON),
                mock(ObservabilityMetrics.class),bridge,mock(MetricsRegistry.class),lifecycle);
            set(controller,"memoryStrategy","explicit");set(controller,"turnTimeoutSeconds",60);
        }
        @SuppressWarnings("unchecked") Flux<StreamChunk> source(String session,String turn,String trace,Flux<StreamChunk> body){
            when(handler.handle(eq(session),eq("fixture input"))).thenReturn(body);
            return Flux.defer(()->{
                try(Scope ignored=root(trace)){
                    Method m=BankController.class.getDeclaredMethod("buildChatPipeline", String.class, String.class, String.class,
                            String.class, String.class, Span.class, String.class, String.class);
                    m.setAccessible(true);
                    return (Flux<StreamChunk>)m.invoke(controller, session, "fixture input", null, turn,
                            UUID.randomUUID().toString(), Span.current(), null, null);
                }catch(Exception e){return Flux.error(e);}
            }).doFinally(ignored->AgentSpanContext.clear());
        }
        void settled()throws Exception{assertTrue(published.tryAcquire(2,TimeUnit.SECONDS));}
    }
    @Test void canonicalResolverDoesNotAllocateRequestOrBusinessAttemptAndRejectsTraceConflict()throws Exception{
        var bridge=new SessionBridge(event->{});var keys=bridge.freezeAcceptedTurn(" s "," adopted-client-key ",TRACE,TRACE);
        assertEquals("s",keys.sessionId());assertEquals("adopted-client-key",keys.turnId());assertEquals(TRACE,keys.wireTraceId());
        var conflict=bridge.freezeAcceptedTurn("s","t",TRACE,"fedcba0987654321fedcba0987654321");assertNull(conflict.wireTraceId());assertEquals(TRACE,conflict.traceId());
        assertNull(bridge.freezeAcceptedTurn("s","t",TRACE,null).wireTraceId());
        assertFalse(bridge.freezeAcceptedTurn("s",null,TRACE,TRACE).hasAcceptedKeys());
        JsonNode json=JSON.valueToTree(StreamChunk.complete("WEALTH","ok").withBankTurnIdentity(keys));
        assertEquals("s",json.path("session_id").asText());assertFalse(json.has("request_id"));assertFalse(json.has("attempt_id"));
        assertFalse(json.has("serverSessionId"));assertFalse(json.has("sessionId"));
    }
    @Test void currentControllerNormalWaitingAndErrorKeepOriginalFinallyPublisherAndSameKeys()throws Exception{
        for(StreamChunk terminal:List.of(StreamChunk.complete("WEALTH","body"),StreamChunk.interrupted("WEALTH","choose"),StreamChunk.error("failure"))){
            Harness h=new Harness(false);List<StreamChunk> seen=new ArrayList<>();List<String> order=new ArrayList<>();
            h.source("session-1","adopted-client-turn",TRACE,Flux.just(StreamChunk.chunk("WEALTH","part"),terminal))
                .doOnNext(c->{assertTrue(h.events.isEmpty(),"Event remains in original finally, not before terminal");seen.add(c);order.add(c.getType().name());})
                .blockLast(Duration.ofSeconds(3));h.settled();
            assertEquals(1,h.publishCalls.get());assertEquals(1,h.events.size());SessionEvent event=h.events.get(0);
            assertEquals("session-1",event.sessionId());assertEquals("adopted-client-turn",event.turnId());assertEquals(TRACE,event.traceId());
            assertEquals(2,seen.size());assertEquals(terminal.getType(),seen.get(1).getType());
            for(var c:seen){assertEquals(event.sessionId(),c.getServerSessionId());assertEquals(event.turnId(),c.getServerTurnId());assertEquals(event.traceId(),c.getServerTraceId());}
            String expected=terminal.getType()==ChunkType.COMPLETE?"COMPLETED":terminal.getType()==ChunkType.INTERRUPTED?"WAITING":"ERROR";
            assertEquals(expected,event.status());assertEquals(expected.equals("ERROR")?SessionEventType.TURN_FAILED:SessionEventType.TURN_COMPLETED,event.eventType());
            assertEquals(0,event.sequence());assertNotNull(event.eventId());
            assertFalse(JSON.valueToTree(seen.get(1)).has("attempt_id"));
        }
    }
    @Test void jsonAggregationAndTypedRoundtripKeepIdentityAndExistingKnowledge()throws Exception{
        var identity=BankTurnIdentity.freezeAccepted("s","t",TRACE,TRACE);
        var terminal=StreamChunk.streamingDone("WEALTH_INTERPRET").withKnowledgeEvidence(KNOWLEDGE).withBankTurnIdentity(identity);
        var adapter=new SseOutputAdapter(JSON);
        var output=(WorkflowOutput)adapter.toJson(Flux.just(StreamChunk.chunk("WEALTH_INTERPRET","first ").withBankTurnIdentity(identity),
            StreamChunk.chunk("WEALTH_INTERPRET","second").withBankTurnIdentity(identity),terminal));
        assertEquals("first second",output.getContent());assertEquals("s",output.getServerSessionId());assertEquals("t",output.getServerTurnId());assertEquals(TRACE,output.getServerTraceId());
        assertEquals(KNOWLEDGE,output.getKnowledgeEvidence());
        var typed=JSON.readValue(JSON.writeValueAsBytes(output),WorkflowOutput.class);assertEquals(TRACE,typed.getServerTraceId());
        var chunk=StreamChunk.fromWorkflowOutput(typed);assertEquals("t",chunk.getServerTurnId());
        var interrupted=StreamChunk.interrupted("WEALTH","q").withBankTurnIdentity(identity).toWorkflowOutput();assertEquals(WorkflowStatus.INTERRUPTED,interrupted.getStatus());assertEquals("t",interrupted.getServerTurnId());
        var error=StreamChunk.error("e").withBankTurnIdentity(identity).toWorkflowOutput();assertEquals(WorkflowStatus.ERROR,error.getStatus());assertEquals(TRACE,error.getServerTraceId());
    }
    static class CaptureEmitter extends SseEmitter {
        final List<String> raw=new CopyOnWriteArrayList<>();Runnable completion;int completeCount;
        @Override public void send(Object value,MediaType media){raw.add(String.valueOf(value));}
        @Override public void send(SseEmitter.SseEventBuilder event){}
        @Override public void onCompletion(Runnable r){completion=r;}
        @Override public void onTimeout(Runnable r){}
        @Override public void onError(java.util.function.Consumer<Throwable> r){}
        @Override public void complete(){completeCount++;}
        @Override public void completeWithError(Throwable t){throw new AssertionError(t);}
    }
    @Test void actualSseSerializationDoesNotAddFramesOrDelayTerminalForPublication()throws Exception{
        Harness h=new Harness(false);CaptureEmitter emitter=new CaptureEmitter();
        var adapter=new SseOutputAdapter(JSON){@Override protected SseEmitter createEmitter(){return emitter;}};
        adapter.toSse(h.source("s","t",TRACE,Flux.just(StreamChunk.chunk("WEALTH","body"),StreamChunk.complete("WEALTH","done").withKnowledgeEvidence(KNOWLEDGE))),mock(HttpServletResponse.class));
        h.settled();assertEquals(3,emitter.raw.size());assertEquals("[DONE]",emitter.raw.get(2));assertEquals(1,emitter.completeCount);
        JsonNode first=JSON.readTree(emitter.raw.get(0)),last=JSON.readTree(emitter.raw.get(1));
        assertEquals("CHUNK",first.path("type").asText());assertEquals("COMPLETE",last.path("type").asText());
        assertEquals("s",first.path("session_id").asText());assertEquals(TRACE,last.path("trace_id").asText());assertEquals(KNOWLEDGE,JSON.convertValue(last.path("knowledgeEvidence"),Map.class));
    }
    @Test void clientCancellationKeepsOriginalCancelStatusAndNoLateTerminal()throws Exception{
        Harness h=new Harness(false);CaptureEmitter emitter=new CaptureEmitter();var adapter=new SseOutputAdapter(JSON){@Override protected SseEmitter createEmitter(){return emitter;}};
        adapter.toSse(h.source("s","t",TRACE,Flux.concat(Flux.just(StreamChunk.chunk("WEALTH","first")),Flux.never())),mock(HttpServletResponse.class));
        assertEquals(1,emitter.raw.size());assertEquals(0,h.publishCalls.get());emitter.completion.run();h.settled();
        assertEquals(1,h.publishCalls.get());assertEquals("CANCELLED",h.events.get(0).status());assertEquals(1,emitter.raw.size());assertEquals(0,emitter.completeCount);
    }
    @Test void publishFailurePreservesIdentityAsAssignmentAndDoesNotClaimCommitOrRetry()throws Exception{
        Harness h=new Harness(true);var seen=h.source("s","t",TRACE,Flux.just(StreamChunk.complete("WEALTH","body"))).collectList().block(Duration.ofSeconds(3));h.settled();
        assertEquals(1,h.publishCalls.get());assertTrue(h.events.isEmpty());assertEquals(1,seen.size());assertEquals("body",seen.get(0).getContent());
        JsonNode wire=JSON.valueToTree(seen.get(0));assertEquals(TRACE,wire.path("trace_id").asText());assertFalse(wire.has("committed"));assertFalse(wire.has("delivered"));
    }
    @Test void concurrentSessionsAndRepeatedSubscriptionsDoNotLeakFrozenIdentity()throws Exception{
        Harness a=new Harness(false),b=new Harness(false);String other="fedcba0987654321fedcba0987654321";
        var sourceA=a.source("session-a","turn-a",TRACE,Flux.just(StreamChunk.complete("WEALTH","A")));
        var sourceB=b.source("session-b","turn-b",other,Flux.just(StreamChunk.complete("WEALTH","B")));
        var fa=CompletableFuture.supplyAsync(()->sourceA.collectList().block());
        var fb=CompletableFuture.supplyAsync(()->sourceB.collectList().block());
        var av=fa.get(3,TimeUnit.SECONDS);var bv=fb.get(3,TimeUnit.SECONDS);a.settled();b.settled();
        assertEquals("session-a",av.get(0).getServerSessionId());assertEquals(TRACE,av.get(0).getServerTraceId());
        assertEquals("session-b",bv.get(0).getServerSessionId());assertEquals(other,bv.get(0).getServerTraceId());
        var second=sourceA.collectList().block(Duration.ofSeconds(3));a.settled();assertEquals("turn-a",second.get(0).getServerTurnId());assertEquals(2,a.publishCalls.get());assertEquals(1,b.publishCalls.get());
    }
    @Test void missingOrConflictingSourceClearsStaleFieldsAndNeverUsesOldTrace(){
        var stale=StreamChunk.complete("WEALTH","ok").withWireIdentity("old-s","old-t",TRACE);
        var missing=stale.withBankTurnIdentity(null);assertNull(missing.getServerSessionId());assertNull(missing.getServerTraceId());
        var conflict=stale.withBankTurnIdentity(BankTurnIdentity.freezeAccepted("new-s","new-t",TRACE,"fedcba0987654321fedcba0987654321"));
        assertEquals("new-t",conflict.getServerTurnId());assertNull(conflict.getServerTraceId());
        assertNull(StreamChunk.think("WEALTH","private thought").withBankTurnIdentity(BankTurnIdentity.freezeAccepted("s","t",TRACE,TRACE)).getServerSessionId());
    }
    @Test void earlyBlankErrorDoesNotInventIdentityOrPublish()throws Exception{
        Harness h=new Harness(false);var output=(WorkflowOutput)h.controller.chat("s",Map.of("message"," "),MediaType.APPLICATION_JSON_VALUE,mock(HttpServletResponse.class));
        assertEquals(WorkflowStatus.ERROR,output.getStatus());assertNull(output.getServerSessionId());assertNull(output.getServerTurnId());assertNull(output.getServerTraceId());assertEquals(0,h.publishCalls.get());
    }
}
