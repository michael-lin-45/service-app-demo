package com.mobileagent.app.observability.payload;

/** Original conversation content. This type must never be logged or attached to telemetry. */
public record SensitivePayload(
        String sessionId,
        String turnId,
        String input,
        String output,
        String classification) {
}
