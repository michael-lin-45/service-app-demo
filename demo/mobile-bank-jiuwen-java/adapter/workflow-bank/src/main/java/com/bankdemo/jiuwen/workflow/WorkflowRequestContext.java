package com.bankdemo.jiuwen.workflow;

import io.opentelemetry.context.Context;
import java.util.Objects;

/** Constructed by the admitted server input boundary; never deserialized from client metadata. */
public record WorkflowRequestContext(String systemKey, String producer, String sessionId,
                                     String inputTurnId, Context observationContext) {
    public WorkflowRequestContext {
        for (String value : new String[] {systemKey, producer, sessionId, inputTurnId}) {
            if (value == null || value.isBlank() || value.length() > 256) throw new IllegalArgumentException("REQUEST_IDENTITY_INVALID");
        }
        Objects.requireNonNull(observationContext, "observationContext");
    }
}
