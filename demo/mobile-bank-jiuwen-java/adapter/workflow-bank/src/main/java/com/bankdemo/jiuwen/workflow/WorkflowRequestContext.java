package com.bankdemo.jiuwen.workflow;

import io.opentelemetry.context.Context;
import java.util.Objects;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputExecutionIdentity;

/** Constructed by the admitted server input boundary; never deserialized from client metadata. */
public record WorkflowRequestContext(String systemKey, String producer, String sessionId,
                                     String inputTurnId, Context observationContext,
                                     InputExecutionIdentity inputExecution,
                                     WorkflowBusinessResultCapture businessResultCapture) {
    public WorkflowRequestContext(String systemKey, String producer, String sessionId,
            String inputTurnId, Context observationContext) {
        this(systemKey, producer, sessionId, inputTurnId, observationContext, null, null);
    }
    public WorkflowRequestContext(String systemKey, String producer, String sessionId,
            String inputTurnId, Context observationContext, InputExecutionIdentity inputExecution) {
        this(systemKey, producer, sessionId, inputTurnId, observationContext, inputExecution, null);
    }
    public WorkflowRequestContext {
        for (String value : new String[] {systemKey, producer, sessionId, inputTurnId}) {
            if (value == null || value.isBlank() || value.length() > 256) throw new IllegalArgumentException("REQUEST_IDENTITY_INVALID");
        }
        Objects.requireNonNull(observationContext, "observationContext");
        if (inputExecution != null && !inputExecution.matches(systemKey, producer, sessionId, inputTurnId))
            throw new IllegalArgumentException("REQUEST_EXECUTION_IDENTITY_MISMATCH");
    }
    public WorkflowRequestContext withObservationContext(Context observationContext) {
        return new WorkflowRequestContext(systemKey, producer, sessionId, inputTurnId, observationContext,
                inputExecution, businessResultCapture);
    }

    /** Compatibility accessor retained for existing transfer-focused callers. */
    public WorkflowBusinessResultCapture transferResultCapture() {
        return businessResultCapture;
    }
}
