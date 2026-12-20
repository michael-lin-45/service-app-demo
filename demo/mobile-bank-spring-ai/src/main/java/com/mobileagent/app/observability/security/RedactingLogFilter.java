package com.mobileagent.app.observability.security;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.filter.Filter;
import ch.qos.logback.core.spi.FilterReply;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.regex.Pattern;

/** Last-line leak guard shared by the console and OTLP appenders. */
public final class RedactingLogFilter extends Filter<ILoggingEvent> {

    private static final int MAX_THROWABLE_DEPTH = 64;
    private static final Pattern THROWABLE_CONTENT_HINT = Pattern.compile(
            "(?i)(prompt|completion|response|input|output|question|message|content|payload|"
                    + "rag[._ -]?query|graph[._ -]?state)");

    private final RedactionService redactionService =
            new RedactionService(DataClassificationPolicy.bankDefaults());

    @Override
    public FilterReply decide(ILoggingEvent event) {
        if (event == null) {
            return FilterReply.NEUTRAL;
        }
        String rendered = event.getFormattedMessage();
        if (rendered == null) {
            rendered = event.getMessage();
        }
        if (redactionService.containsUnsafeLogPayload(rendered)) {
            return FilterReply.DENY;
        }
        IThrowableProxy throwable = event.getThrowableProxy();
        if (throwable == null) {
            return FilterReply.NEUTRAL;
        }

        // ThrowableProxy cannot be rewritten safely. Inspect every message in the cause and
        // suppressed chains; deny the whole event if any node looks content-bearing. Class names
        // and operational messages such as "request timed out" remain available for diagnosis.
        Set<IThrowableProxy> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        return containsUnsafeThrowable(throwable, visited, 0)
                ? FilterReply.DENY
                : FilterReply.NEUTRAL;
    }

    private boolean containsUnsafeThrowable(
            IThrowableProxy throwable, Set<IThrowableProxy> visited, int depth) {
        if (throwable == null) {
            return false;
        }
        if (depth > MAX_THROWABLE_DEPTH || !visited.add(throwable)) {
            return true;
        }
        String message = throwable.getMessage();
        if (redactionService.containsUnsafeLogPayload(message)
                || (message != null && THROWABLE_CONTENT_HINT.matcher(message).find())) {
            return true;
        }
        if (containsUnsafeThrowable(throwable.getCause(), visited, depth + 1)) {
            return true;
        }
        IThrowableProxy[] suppressed = throwable.getSuppressed();
        if (suppressed != null) {
            for (IThrowableProxy candidate : suppressed) {
                if (containsUnsafeThrowable(candidate, visited, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }
}
