package com.bankdemo.jiuwen.workflow;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class OwnedSpanParentClockTest {
 @Test void externalAliasDoesNotAdmitOriginalHandle(){try(var p=SdkTracerProvider.builder().build()){
  var t=p.get("owner");var s=t.spanBuilder("parent").startSpan();var c=OwnedSpanContexts.with(Context.root(),s);
  assertFalse(Span.fromContext(c).isRecording());assertSame(c,OwnedSpanContexts.forChildSpan(c,t));s.end();
 }}
 @Test void onlyBuilderReceivesRecordingOriginal(){try(var p=SdkTracerProvider.builder().build()){
  var t=p.get("owner");var s=t.spanBuilder("parent").startSpan();var c=OwnedSpanContexts.internalNode(Context.root(),s,t);
  assertFalse(Span.fromContext(c).isRecording());assertSame(s,Span.fromContext(OwnedSpanContexts.forChildSpan(c,t)));assertFalse(Span.fromContext(c).isRecording());s.end();
 }}
 @Test void foreignPrimaryAndMissingPrivateOwnerDoNotBorrow(){try(var p=SdkTracerProvider.builder().build()){
  var t=p.get("owner");var s=t.spanBuilder("parent").startSpan();var f=t.spanBuilder("foreign").startSpan();var c=OwnedSpanContexts.internalNode(Context.root(),s,t).with(Span.wrap(f.getSpanContext()));
  assertSame(c,OwnedSpanContexts.forChildSpan(c,t));var noOwner=Context.root().with(Span.wrap(s.getSpanContext()));assertSame(noOwner,OwnedSpanContexts.forChildSpan(noOwner,t));f.end();s.end();
 }}
 @Test void differentProviderAndDifferentTracerCannotBorrowLocalAnchor(){try(var p=SdkTracerProvider.builder().build();var q=SdkTracerProvider.builder().build()){
  var t=p.get("owner");var f=q.get("owner");var s=t.spanBuilder("parent").startSpan();var c=OwnedSpanContexts.internalNode(Context.root(),s,t);
  assertSame(c,OwnedSpanContexts.forChildSpan(c,f));assertSame(c,OwnedSpanContexts.forChildSpan(c,p.get("other-scope")));
  var child=f.spanBuilder("foreign-child").setParent(OwnedSpanContexts.forChildSpan(c,f)).startSpan();assertNotSame(ProductSpanClockFixture.Capture.anchor(s),ProductSpanClockFixture.Capture.anchor(child));child.end();s.end();
 }}
 @Test void endedParentDoesNotExposeHandle(){try(var p=SdkTracerProvider.builder().build()){
  var t=p.get("owner");var s=t.spanBuilder("parent").startSpan();var c=OwnedSpanContexts.internalNode(Context.root(),s,t);s.end();assertSame(c,OwnedSpanContexts.forChildSpan(c,t));
 }}
 @Test void nestedScopesRestoreOriginalAliasAndContext(){try(var p=SdkTracerProvider.builder().build()){
  var t=p.get("owner");var a=t.spanBuilder("a").startSpan();var b=t.spanBuilder("b").startSpan();var previous=Context.current();
  try(var outer=OwnedSpanContexts.internalNode(previous,a,t).makeCurrent()){
   try(var inner=OwnedSpanContexts.internalNode(Context.current(),b,t).makeCurrent()){assertSame(b,Span.fromContext(OwnedSpanContexts.forChildSpan(Context.current(),t)));}
   assertFalse(Span.current().isRecording());assertSame(a,Span.fromContext(OwnedSpanContexts.forChildSpan(Context.current(),t)));
  }assertSame(previous,Context.current());b.end();a.end();
 }}
}
