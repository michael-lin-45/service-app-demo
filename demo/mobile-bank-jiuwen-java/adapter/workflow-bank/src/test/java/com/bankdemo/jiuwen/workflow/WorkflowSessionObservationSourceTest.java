package com.bankdemo.jiuwen.workflow;
import com.bankdemo.jiuwen.result.meter.*;
import com.fasterxml.jackson.databind.*;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.*;
import com.openjiuwen.service.spec.dto.*;
import com.openjiuwen.service.spec.spi.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowSessionObservationSourceTest {
 @TempDir Path temp;
 NativeExecutionMeter delegate() {
  var value=mock(NativeExecutionMeter.class);
  when(value.beginLlm(any())).thenAnswer(i->mock(NativeExecutionMeter.LlmMeasurement.class));return value;
 }
 WorkflowSessionObservationSource.Key key(String session){return new WorkflowSessionObservationSource.Key(session,UUID.randomUUID().toString(),UUID.randomUUID().toString(),UUID.randomUUID().toString().replace("-",""));}
 TrustedExecution.TrustedLlmCall call(WorkflowSessionObservationSource.Key key,String modelId) {
  return new TrustedExecution.TrustedLlmCall(null,null,"controlled-fixture",false,modelId,null,
    new TrustedExecution.P05RequestContext(key.session(),key.turn(),key.request(),key.trace()));
 }
 NativeExecutionMeter.LlmMeasurement begin(WorkflowSessionObservationSource source,WorkflowSessionObservationSource.Key key) {
  var measurement=source.beginLlm(call(key,UUID.randomUUID().toString()));measurement.providerStartedAt(-100,1000);return measurement;
 }
 TrustedExecution.TrustedProviderUsage usage(String response,String inState,Long in,String outState,Long out) {
  return new TrustedExecution.TrustedProviderUsage("controlled-provider-fixture-v1",response,inState,in,outState,out);
 }
 void complete(NativeExecutionMeter.LlmMeasurement measurement,long input,long output) {
  measurement.providerUsage(usage("fixture-response","PRESENT",input,"PRESENT",output));measurement.finish(new TrustedExecution.TrustedLlmCompletion("COMPLETED",1));
 }
 void path(WorkflowSessionObservationSource.Turn turn,String intent) {
  turn.entered(WorkflowSessionObservationSource.Role.DOMAIN,null);turn.entered(WorkflowSessionObservationSource.Role.CONTEXT,null);
  turn.entered(WorkflowSessionObservationSource.Role.SUBGRAPH,null);turn.entered(WorkflowSessionObservationSource.Role.L2,intent);turn.selectedIntent(intent);
 }
 @Test void sameKeyThreeCompletedCallsProduceFundTraceDiagnosticTotalWithoutRawContent() {
  var source=new WorkflowSessionObservationSource(delegate());var key=key("fund");try(var turn=source.open(key)) {
   path(turn,"WEALTH_INTERPRET");complete(begin(source,key),2455,108);complete(begin(source,key),167,47);complete(begin(source,key),380,563);
   var snapshot=turn.freeze();assertEquals("AVAILABLE",snapshot.tokenState());assertEquals(3720,snapshot.fields().get("tokens"));
   assertEquals("WEALTH_INTERPRET",snapshot.fields().get("intent"));assertEquals("L0:DomainRouter → L1:ContextRouter → L1:SubGraphRouter → L2:WEALTH_INTERPRET",snapshot.fields().get("agent_path"));
   assertEquals(Set.of("tokens","intent","agent_path"),snapshot.fields().keySet());assertEquals(3,snapshot.startedModels());
  }
 }
 @Test void balanceOneCallKeepsActualSubIntentAndMeasuredTokens() {
  var source=new WorkflowSessionObservationSource(delegate());var key=key("balance");try(var turn=source.open(key)) {
   path(turn,"BILL_ACCOUNT_QUERY");complete(begin(source,key),2321,109);
   assertEquals(2430,turn.freeze().fields().get("tokens"));assertEquals("BILL_ACCOUNT_QUERY",turn.freeze().fields().get("intent"));
  }
 }
 @Test void presentZeroIsDistinctFromNoModelObservation() {
  var source=new WorkflowSessionObservationSource(delegate());var zero=key("zero");try(var turn=source.open(zero)) {
   complete(begin(source,zero),0,0);assertEquals(0,turn.freeze().fields().get("tokens"));
  }
  try(var turn=source.open(key("missing"))) {assertFalse(turn.freeze().fields().containsKey("tokens"));assertEquals("NOT_OBSERVED",turn.freeze().tokenState());}
 }
 @Test void partialInFlightInvalidAndOversizedUsageRemainUnknown() {
  var source=new WorkflowSessionObservationSource(delegate());
  var incomplete=key("pending");try(var turn=source.open(incomplete)) {begin(source,incomplete);assertEquals("INCOMPLETE",turn.freeze().tokenState());}
  for(var sample:List.of(usage("r","PRESENT",1L,"MISSING",null),usage("r","PRESENT",-1L,"PRESENT",1L),usage("r","PRESENT",(long)Integer.MAX_VALUE,"PRESENT",1L))) {
   var key=key("invalid");try(var turn=source.open(key)) {var measurement=begin(source,key);measurement.providerUsage(sample);measurement.finish(new TrustedExecution.TrustedLlmCompletion("COMPLETED",1));assertFalse(turn.freeze().fields().containsKey("tokens"));}
  }
 }
 @Test void fullFourKeyScopePreventsParallelOrSameSessionOtherRequestMixing() throws Exception {
  var source=new WorkflowSessionObservationSource(delegate());var first=key("shared");var second=new WorkflowSessionObservationSource.Key(first.session(),first.turn(),UUID.randomUUID().toString(),first.trace());
  var executor=Executors.newFixedThreadPool(2);
  try(var a=source.open(first);var b=source.open(second)) {
   var fa=executor.submit(()->complete(begin(source,first),2,3));var fb=executor.submit(()->complete(begin(source,second),7,11));fa.get();fb.get();
   complete(begin(source,key("foreign")),100,100);
   assertEquals(5,a.freeze().fields().get("tokens"));assertEquals(18,b.freeze().fields().get("tokens"));
  } finally {executor.shutdownNow();}
 }
 @Test void sameHandleFinishAndFrozenRetryCannotDuplicateOrTakeLateUsage() {
  var source=new WorkflowSessionObservationSource(delegate());var key=key("freeze");try(var turn=source.open(key)) {
   var measurement=begin(source,key);complete(measurement,2,3);measurement.finish(new TrustedExecution.TrustedLlmCompletion("COMPLETED",1));
   var snapshot=turn.freeze();measurement.providerUsage(usage("changed","PRESENT",99L,"PRESENT",99L));
   assertSame(snapshot,turn.freeze());assertEquals(5,snapshot.fields().get("tokens"));
  }
 }
 @Test void streamingMissingFieldsMergeButConflictingResponseIdentityIsUnknown() {
  var source=new WorkflowSessionObservationSource(delegate());var key=key("stream");try(var turn=source.open(key)) {
   var measurement=begin(source,key);measurement.providerUsage(usage("same","PRESENT",4L,"MISSING",null));measurement.providerUsage(usage("same","MISSING",null,"PRESENT",6L));measurement.finish(new TrustedExecution.TrustedLlmCompletion("COMPLETED",1));assertEquals(10,turn.freeze().fields().get("tokens"));
  }
  key=key("conflict");try(var turn=source.open(key)) {
   var measurement=begin(source,key);measurement.providerUsage(usage("one","PRESENT",1L,"PRESENT",2L));measurement.providerUsage(usage("two","PRESENT",1L,"PRESENT",2L));measurement.finish(new TrustedExecution.TrustedLlmCompletion("COMPLETED",1));assertFalse(turn.freeze().fields().containsKey("tokens"));
  }
 }
 @Test void sourceBoundsOrDuplicateExecutionIdentityNeverPublishPartialTotals() {
  var source=new WorkflowSessionObservationSource(delegate());var key=key("bound");try(var turn=source.open(key)) {
   for(int i=0;i<33;i++)complete(begin(source,key),1,1);
   assertEquals("SOURCE_GAP",turn.freeze().tokenState());assertFalse(turn.freeze().fields().containsKey("tokens"));
  }
  key=key("duplicate");try(var turn=source.open(key)) {
   var original=call(key,UUID.randomUUID().toString());complete(source.beginLlm(original),1,1);source.beginLlm(original);
   assertEquals("SOURCE_GAP",turn.freeze().tokenState());
  }
 }
 @Test void decoratorPreservesOriginalHandlesCallbacksReturnAndFailure() {
  var delegate=delegate();var original=mock(NativeExecutionMeter.LlmMeasurement.class);when(delegate.beginLlm(any())).thenReturn(original);
  var source=new WorkflowSessionObservationSource(delegate);var key=key("delegation");
  try(var turn=source.open(key)) {
   var call=call(key,UUID.randomUUID().toString());var measurement=source.beginLlm(call);var usage=usage("r","PRESENT",1L,"PRESENT",2L);
   measurement.startedAt(1);measurement.providerStartedAt(2,3);measurement.providerUsage(usage);measurement.providerExchange(null);measurement.firstOutput(4);
   var failure=new IllegalStateException("fixture-only");doThrow(failure).when(original).finish(any());
   assertSame(failure,assertThrows(IllegalStateException.class,()->measurement.finish(new TrustedExecution.TrustedLlmCompletion("COMPLETED",5))));
   assertEquals("SOURCE_GAP",turn.freeze().tokenState());
   verify(delegate,times(1)).beginLlm(same(call));verify(original,times(1)).providerUsage(same(usage));verify(original,times(1)).startedAt(1);verify(original,times(1)).providerStartedAt(2,3);verify(original,times(1)).firstOutput(4);verify(original,times(1)).providerExchange(null);
  }
 }
 @Test void boundedActiveTurnsDuplicateOwnersAndInvalidPathCannotPublishMisleadingFields() {
  var source=new WorkflowSessionObservationSource(delegate());var key=key("duplicate-owner");
  try(var first=source.open(key);var duplicate=source.open(key)) {
   complete(begin(source,key),1,2);
   assertEquals("SOURCE_GAP",first.freeze().tokenState());assertEquals("SOURCE_GAP",duplicate.freeze().tokenState());
  }
  var turns=new ArrayList<WorkflowSessionObservationSource.Turn>();
  try {
   for(int i=0;i<8;i++)turns.add(source.open(key("active"+i)));
   try(var duplicate=source.open(turns.get(0).key)) {
    assertEquals("SOURCE_GAP",duplicate.freeze().tokenState());assertEquals("SOURCE_GAP",turns.get(0).freeze().tokenState());
   }
   var rejectedKey=key("rejected");try(var rejected=source.open(rejectedKey)) {
    complete(begin(source,rejectedKey),1,2);assertEquals("SOURCE_GAP",rejected.freeze().tokenState());
   }
  } finally {turns.forEach(WorkflowSessionObservationSource.Turn::close);}
  key=key("invalid-path");try(var turn=source.open(key)) {
   turn.selectedIntent("TRANSFER");turn.selectedIntent("WEALTH_INTERPRET");
   turn.entered(WorkflowSessionObservationSource.Role.L2,"client-untrusted");
   assertFalse(turn.freeze().fields().containsKey("intent"));assertFalse(turn.freeze().fields().containsKey("agent_path"));
  }
  key=key("missing-outcome");try(var turn=source.open(key)) {
   var measurement=begin(source,key);measurement.providerUsage(usage("r","PRESENT",1L,"PRESENT",2L));
   assertDoesNotThrow(()->measurement.finish(new TrustedExecution.TrustedLlmCompletion(null,1)));
   assertFalse(turn.freeze().fields().containsKey("tokens"));
  }
 }
 @Test void existingSdkDoesNotCopyExtraRootResponseFieldsIntoTheDurableEvent() throws Exception {
  var events=new ArrayList<JsonNode>();var mapper=new ObjectMapper();
  SessionEventTransport transport=(id,producer,body)->{try{events.add(mapper.readTree(body));}catch(Exception e){throw new IllegalStateException(e);}return new SessionEventTransport.DeliveryReceipt(SessionEventTransport.Disposition.ACCEPTED,id,null);};
  try(var outbox=new SessionEventOutbox(temp.resolve("sdk-input.db"),"mobile-bank-jiuwen-java-workflow",transport,Clock.systemUTC(),Duration.ZERO,Duration.ZERO)) {
   var request=new ServeRequest();request.setConversationId("existing-api");request.setMessages(List.of(Map.of("role","user","content","controlled fixture")));
   var boundary=new InputTurnBoundaryFactory("mobile-bank-jiuwen-java-workflow",outbox,Clock.systemUTC()).open(request);
   var result=new ServeRootResult(ServeRootState.COMPLETED,new QueryResponse(Map.of("content","controlled reply","intent","BILL_ACCOUNT_QUERY","agent_path","L2:BILL_ACCOUNT_QUERY","tokens",2430),"existing-api"),null);
   boundary.finishDurably(result);boundary.finishDurably(result);assertEquals(1,outbox.retryPending(true,10));assertEquals(1,events.size());
   var projection=events.get(0).path("safe_projection");assertFalse(projection.has("intent"));assertFalse(projection.has("agent_path"));assertFalse(projection.has("tokens"));
  }
 }
}
