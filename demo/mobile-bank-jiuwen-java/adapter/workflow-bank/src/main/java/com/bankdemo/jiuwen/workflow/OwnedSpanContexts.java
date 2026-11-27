package com.bankdemo.jiuwen.workflow;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.context.Context;
import java.util.Objects;
/** Private candidate: nonrecording view of an actually owned span, not a new root or owner. */
final class OwnedSpanContexts {
 private static final io.opentelemetry.context.ContextKey<InternalParent> ACTUAL_PARENT = io.opentelemetry.context.ContextKey.named("bank-owned-actual-parent-for-builder");
 private record InternalParent(Span span,io.opentelemetry.api.trace.Tracer owner) {}
 static Span alias(Span actual){return Span.wrap(Objects.requireNonNull(actual).getSpanContext());}
 static Context with(Context parent,Span actual){return Objects.requireNonNull(parent).with(alias(actual));}
 static Context internalNode(Context parent,Span actual,io.opentelemetry.api.trace.Tracer owner){return Objects.requireNonNull(parent).with(alias(actual)).with(ACTUAL_PARENT,new InternalParent(actual,Objects.requireNonNull(owner)));}
 /** Only this bank-created context carries the original handle; business context remains an alias. */
 static Context forChildSpan(Context context,io.opentelemetry.api.trace.Tracer owner){
  InternalParent captured=context.get(ACTUAL_PARENT);
  Span actual=captured!=null && captured.owner()==owner?captured.span():null;
  return actual!=null && actual.isRecording()
    && sameIdentity(actual.getSpanContext(),Span.fromContext(context).getSpanContext())
    ? context.with(actual) : context;
 }
    /** Exact original identity fields, with full trace-flags value instead of bridge object equality. */
    static boolean sameIdentity(SpanContext expected, SpanContext observed) {
        return expected != null && observed != null
                && expected.getTraceId().equals(observed.getTraceId())
                && expected.getSpanId().equals(observed.getSpanId())
                && expected.getTraceFlags().asByte() == observed.getTraceFlags().asByte()
                && expected.getTraceState().equals(observed.getTraceState())
                && observed.getTraceState().equals(expected.getTraceState())
                && expected.isRemote() == observed.isRemote()
                && expected.isValid() == observed.isValid()
                && expected.isSampled() == observed.isSampled();
    }
}
