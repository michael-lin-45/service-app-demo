package com.mobileagent.app.observability.security;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.filter.Filter;
import ch.qos.logback.core.spi.FilterReply;

/** Last-line leak guard shared by the console and OTLP appenders. */
public final class RedactingLogFilter extends Filter<ILoggingEvent> {

    private final RedactionService redactionService =
            new RedactionService(DataClassificationPolicy.bankDefaults());

    @Override
    public FilterReply decide(ILoggingEvent event) {
        if (event == null) {
            return FilterReply.NEUTRAL;
        }
        // A Logback filter cannot rewrite ThrowableProxy contents. Fail closed because exception
        // messages can echo provider response bodies or prompt fragments.
        if (event.getThrowableProxy() != null) {
            return FilterReply.DENY;
        }
        String rendered = event.getFormattedMessage();
        if (rendered == null) {
            rendered = event.getMessage();
        }
        return redactionService.containsUnsafeLogPayload(rendered)
                ? FilterReply.DENY
                : FilterReply.NEUTRAL;
    }
}
