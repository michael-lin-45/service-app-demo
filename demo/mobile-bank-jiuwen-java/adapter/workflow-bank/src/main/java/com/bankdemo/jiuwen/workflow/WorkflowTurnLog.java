package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.logs.JavaExecutionLogBridge;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import java.time.Instant;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** A content-free observation of the existing workflow turn, independent of delivery or settlement. */
@Component
@ConditionalOnProperty(prefix = "workflow.bank.logs", name = "enabled", havingValue = "true")
final class WorkflowTurnLog {
    private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final String EVENT = "workflow.turn.observed";
    private final Logger logger;

    WorkflowTurnLog(SdkLoggerProvider provider, @Value("${openjiuwen.service.otel.service-name:}") String producer) {
        if (!WorkflowBankApplication.PRODUCER.equals(producer)) {
            throw new IllegalArgumentException("WORKFLOW_LOG_PRODUCER_MISMATCH");
        }
        logger = provider.get("bank-workflow.turn");
    }

    /** Source identities are from the same admitted bank input, not client metadata or SDK-native labels. */
    void observed(Span root, WorkflowRequestContext request, String requestId) {
        observe(root, request, requestId, EVENT);
    }

    void failed(Span root, WorkflowRequestContext request, String requestId) {
        observe(root, request, requestId, "workflow.turn.failed");
    }

    private void observe(Span root, WorkflowRequestContext request, String requestId, String event) {
        if (request == null || root == null
                || !WorkflowBankApplication.SYSTEM_KEY.equals(request.systemKey())
                || !WorkflowBankApplication.PRODUCER.equals(request.producer())
                || !JavaExecutionLogBridge.safeIdentity(request.sessionId())
                || !OwnedSpanContexts.sameIdentity(root.getSpanContext(), Span.fromContext(request.observationContext()).getSpanContext())) {
            return;
        }
        emit(root, request.inputTurnId(), requestId, request, event);
    }

    /** Compatibility path: a real trace log without a session remains a valid trace log. */
    void observed(Span root, String turnId, String requestId) {
        emit(root, turnId, requestId, null, EVENT);
    }

    private void emit(Span root, String turnId, String requestId, WorkflowRequestContext request, String event) {
        if (root == null || !root.getSpanContext().isValid() || !root.getSpanContext().isSampled()
                || !validId(turnId) || !validId(requestId)) {
            return;
        }
        try {
            var execution = ObservedGraphTracer.inputExecution(request);
            if (execution != null && !root.isRecording()) return;
            root.setAttribute("input.request.id", requestId);
            var record = logger.logRecordBuilder().setContext(OwnedSpanContexts.with(Context.root(), root)).setTimestamp(Instant.now())
                    .setEventName(event).setBody(event).setSeverity(EVENT.equals(event) ? Severity.INFO : Severity.ERROR)
                    .setSeverityText(EVENT.equals(event) ? "INFO" : "ERROR")
                    .setAttribute("turn.id", turnId).setAttribute("request.id", requestId);
            if (request != null) {
                record.setAttribute("session.id", request.sessionId())
                        .setAttribute("system.key", request.systemKey())
                        .setAttribute("producer", request.producer());
            }
            if (execution != null) {
                record.setAttribute("bank.input.execution.id", execution.executionId())
                        .setAttribute("bank.input.execution.version", com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputTurnBoundaryFactory.INPUT_EXECUTION_VERSION)
                        .setAttribute("bank.input.execution.source_mode", com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputTurnBoundaryFactory.INPUT_EXECUTION_SOURCE_MODE);
            }
            record.emit();
        } catch (RuntimeException ignored) {
            // The observation must not alter the business terminal or emit exception text.
        }
    }

    private static boolean validId(String value) {
        return JavaExecutionLogBridge.safeIdentity(value) && UUID.matcher(value).matches();
    }
}
