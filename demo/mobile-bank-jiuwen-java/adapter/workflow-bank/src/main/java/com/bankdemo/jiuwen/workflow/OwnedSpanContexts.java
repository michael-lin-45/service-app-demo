package com.bankdemo.jiuwen.workflow;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.context.Context;
import java.util.Objects;
/** Private candidate: nonrecording view of an actually owned span, not a new root or owner. */
final class OwnedSpanContexts {
 static Span alias(Span actual){return Span.wrap(Objects.requireNonNull(actual).getSpanContext());}
 static Context with(Context parent,Span actual){return Objects.requireNonNull(parent).with(alias(actual));}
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
