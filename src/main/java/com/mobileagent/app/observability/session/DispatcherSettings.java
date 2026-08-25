package com.mobileagent.app.observability.session;

import java.time.Duration;

public record DispatcherSettings(
        int batchSize,
        int maxAttempts,
        Duration initialBackoff,
        Duration maxBackoff,
        Duration staleAfter) {

    public DispatcherSettings {
        if (batchSize < 1 || maxAttempts < 1) {
            throw new IllegalArgumentException("batchSize and maxAttempts must be positive");
        }
        if (initialBackoff.isNegative() || initialBackoff.isZero()
                || maxBackoff.compareTo(initialBackoff) < 0
                || staleAfter.isNegative()
                || staleAfter.isZero()) {
            throw new IllegalArgumentException("Dispatcher durations are invalid");
        }
    }
}
