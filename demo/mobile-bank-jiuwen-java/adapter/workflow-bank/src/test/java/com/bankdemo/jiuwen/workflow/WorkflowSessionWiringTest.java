package com.bankdemo.jiuwen.workflow;
import com.bankdemo.jiuwen.result.meter.*;
import com.fasterxml.jackson.databind.*;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.*;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.Context;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class WorkflowSessionWiringTest {
 @TempDir Path temp;
 static final String SYS=WorkflowBankApplication.SYSTEM_KEY,PROD=WorkflowBankApplication.PRODUCER;
 static final String TRACE="31392d8822f229dcacd3cc2e5c0e93e5";
 final List<JsonNode> events=new ArrayList<>();
 NativeExecutionMeter delegate(){var d=mock(NativeExecutionMeter.class);when(d.beginLlm(any())).thenReturn(mock(NativeExecutionMeter.LlmMeasurement.class));return d;}
 Span root(){return Span.wrap(SpanContext.create(TRACE,"5956344bf23a029a",TraceFlags.getSampled(),TraceState.getDefault()));}
 SessionEventOutbox outbox() throws Exception{return new SessionEventOutbox(temp.resolve("events.db"),PROD,(id,p,body)->{try{events.add(new ObjectMapper().readTree(body));}catch(Exception e){throw new IllegalStateException(e);}return new SessionEventTransport.DeliveryReceipt(SessionEventTransport.Disposition.ACCEPTED,id,null);},Clock.systemUTC(),Duration.ZERO,Duration.ZERO);}
 WorkflowInputBoundary open(boolean owned,SessionEventOutbox box,WorkflowSessionObservationSource source,String trace){return WorkflowInputBoundary.openObserved(owned,WorkflowBankChatController.inputFactory(owned,box),SYS,PROD,"private-wiring","controlled fixture",Context.root().with(root()),root(),false,false,UUID.randomUUID().toString(),trace,source);}
 void measure(WorkflowSessionObservationSource source,WorkflowSessionObservationSource.Turn turn,boolean complete,long in,long out){
  var k=turn.key;var m=source.beginLlm(new TrustedExecution.TrustedLlmCall(null,null,"controlled",false,UUID.randomUUID().toString(),null,new TrustedExecution.P05RequestContext(k.session(),k.turn(),k.request(),k.trace())));
  m.providerStartedAt(-100,1000);m.providerUsage(new TrustedExecution.TrustedProviderUsage("controlled-v1","fixture","PRESENT",in,complete?"PRESENT":"MISSING",complete?out:null));m.finish(new TrustedExecution.TrustedLlmCompletion("COMPLETED",1));
 }
 void route(WorkflowSessionObservationSource.Turn t){t.entered(WorkflowSessionObservationSource.Role.DOMAIN,null);t.entered(WorkflowSessionObservationSource.Role.CONTEXT,null);t.entered(WorkflowSessionObservationSource.Role.SUBGRAPH,null);t.entered(WorkflowSessionObservationSource.Role.L2,"WEALTH_INTERPRET");t.selectedIntent("WEALTH_INTERPRET");}
 @Test void ownedMintedTurnAndActualUsageFreezeIntoOneDurableEvent() throws Exception {
  try(var box=outbox()){
   var source=new WorkflowSessionObservationSource(delegate());var input=open(true,box,source,TRACE);var turn=input.observationTurn();
   assertNotNull(turn);assertEquals(input.request().inputTurnId(),turn.key.turn());assertNotNull(input.request().inputExecution());
   route(turn);measure(source,turn,true,11,7);var result=WorkflowInputBoundary.completed("private-wiring","reply");
   var first=input.settleDurably(result);turn.selectedIntent("TRANSFER");assertEquals(first.eventId(),input.settleDurably(result).eventId());
   assertEquals(1,box.retryPending(true,10));assertEquals(1,events.size());var p=events.get(0).path("safe_projection");
   assertEquals(18,p.path("tokens").asInt());assertEquals("WEALTH_INTERPRET",p.path("intent").asText());assertEquals("L0:DomainRouter → L1:ContextRouter → L1:SubGraphRouter → L2:WEALTH_INTERPRET",p.path("agent_path").asText());
   assertEquals(turn.key.turn(),events.get(0).path("turn_id").asText());assertEquals(TRACE,events.get(0).path("trace_id").asText());input.closeObservation();
  }
 }
 @Test void ordinaryOverloadAcceptsMeasuredZeroWithoutInventingUsage() throws Exception {
  try(var box=outbox()){var s=new WorkflowSessionObservationSource(delegate());var i=open(false,box,s,TRACE);route(i.observationTurn());measure(s,i.observationTurn(),true,0,0);i.settleDurably(WorkflowInputBoundary.completed("private-wiring","reply"));assertEquals(1,box.retryPending(true,10));assertTrue(events.get(0).path("safe_projection").has("tokens"));assertEquals(0,events.get(0).path("safe_projection").path("tokens").asInt());i.closeObservation();}
 }
 @Test void partialUsageOnFailedTurnKeepsPathButOmitsTokens() throws Exception {
  try(var box=outbox()){var s=new WorkflowSessionObservationSource(delegate());var i=open(true,box,s,TRACE);route(i.observationTurn());measure(s,i.observationTurn(),false,11,0);i.settleDurably(WorkflowInputBoundary.failed("private-wiring"));assertEquals(1,box.retryPending(true,10));var e=events.get(0);assertEquals("TURN_FAILED",e.path("event_type").asText());assertFalse(e.path("safe_projection").has("tokens"));assertTrue(e.path("safe_projection").has("agent_path"));i.closeObservation();}
 }
 @Test void traceMismatchCannotAttachOptionalFieldsToAnotherBoundary() throws Exception {
  try(var box=outbox()){var s=new WorkflowSessionObservationSource(delegate());var i=open(true,box,s,"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");route(i.observationTurn());measure(s,i.observationTurn(),true,9,8);i.settleDurably(WorkflowInputBoundary.completed("private-wiring","reply"));assertEquals(1,box.retryPending(true,10));var p=events.get(0).path("safe_projection");assertFalse(p.has("tokens"));assertFalse(p.has("agent_path"));assertFalse(p.has("intent"));i.closeObservation();}
 }
 @Test void disabledSourceUsesOriginalSignatureAndEmitsNoNewFields() throws Exception {
  try(var box=outbox()){var i=open(false,box,null,TRACE);assertNull(i.observationTurn());i.settleDurably(WorkflowInputBoundary.completed("private-wiring","reply"));assertEquals(1,box.retryPending(true,10));var p=events.get(0).path("safe_projection");assertFalse(p.has("tokens"));assertFalse(p.has("intent"));assertFalse(p.has("agent_path"));i.closeObservation();}
 }
 @Test void contextCancelRecordsOnlyActuallyEnteredRouterStages() {
  Model model=mock(Model.class);when(model.invoke(org.mockito.ArgumentMatchers.<java.util.List<com.openjiuwen.core.foundation.llm.schema.BaseMessage>>any())).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(AssistantMessage.builder().content("{\"route_type\":\"CANCEL\"}").build()));
  var entered=new ArrayList<WorkflowSessionObservationSource.Role>();
  var router=new BankLayeredIntentRouter(layer->model,io.opentelemetry.api.OpenTelemetry.noop().getTracer("fixture"),Map.of("WEALTH",Set.of("基金")),Map.of("WEALTH",Set.of("WEALTH_INTERPRET")),Map.of(),1000,entered::add);
  var result=router.route("取消基金解读",new BankLayeredIntentRouter.Context("WEALTH_INTERPRET","WEALTH","哪只基金？",List.of()));
  assertEquals(BankLayeredIntentRouter.ContextDecision.CANCEL,result.contextDecision());assertEquals(List.of(WorkflowSessionObservationSource.Role.DOMAIN,WorkflowSessionObservationSource.Role.CONTEXT),entered);
 }
}
