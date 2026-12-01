package com.mobileagent.app.observability;

import com.mobileagent.app.observability.security.DataClassificationPolicy;
import com.mobileagent.app.observability.security.RedactionService;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import java.time.Instant;
import java.util.regex.Pattern;

/** Records the accepted turn identity when its chat pipeline terminates. */
public final class BankTurnLog {
    private static final String EVENT = "bank.turn.observed";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Pattern CREDENTIAL_LIKE_ID =
            Pattern.compile("(?i)(?<![A-Za-z0-9_])(?:sk|ak)-[A-Za-z0-9_-]{8,}");
    // Mobile-generated turn IDs include an epoch millisecond component, which is an operational ID.
    private static final Pattern MOBILE_TURN_ID = Pattern.compile("t-\\d{13}-[a-z0-9]{1,12}");
    private static final RedactionService REDACTION = new RedactionService(DataClassificationPolicy.bankDefaults());

    private BankTurnLog() {}

    public static void observed(Span span, BankTurnIdentity identity) {
        var spanContext = span.getSpanContext();
        if (identity == null || !spanContext.isValid() || !spanContext.isSampled()
                || !spanContext.getTraceId().equals(identity.wireTraceId())
                || !safeId(identity.sessionId())
                || !(safeId(identity.turnId()) || isMobileTurnId(identity.turnId()))) {
            return;
        }
        try {
            GlobalOpenTelemetry.get().getLogsBridge().get("mobilebank.spring.turn")
                    .logRecordBuilder()
                    .setContext(Context.root().with(span))
                    .setTimestamp(Instant.now())
                    .setBody(EVENT)
                    .setSeverity(Severity.INFO)
                    .setSeverityText("INFO")
                    .setAttribute("session.id", identity.sessionId())
                    .setAttribute("turn.id", identity.turnId())
                    .emit();
        } catch (RuntimeException ignored) {
            // Exporter failures must not interrupt the session publication or chat lifecycle.
        }
    }

    private static boolean safeId(String value) {
        return value != null && ID.matcher(value).matches()
                && !CREDENTIAL_LIKE_ID.matcher(value).find() && value.equals(REDACTION.redactFreeText(value));
    }

    private static boolean isMobileTurnId(String value) {
        return value != null && MOBILE_TURN_ID.matcher(value).matches();
    }
}
