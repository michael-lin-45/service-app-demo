package com.mobileagent.app.observability.security;

import io.opentelemetry.api.trace.Span;

/** Single guarded exit for manually-added OpenTelemetry attributes. */
public final class RedactingObservationHandler {

    private final RedactionService redactionService;

    public RedactingObservationHandler(RedactionService redactionService) {
        this.redactionService = redactionService;
    }

    public void setAttribute(Span span, String key, Object value) {
        if (span == null) {
            return;
        }
        redactionService.sanitizeSpanAttribute(key, value)
                .ifPresent(safeValue -> span.setAttribute(key, safeValue));
    }

    public String token(String namespace, String source) {
        return redactionService.stableToken(namespace, source);
    }
}
