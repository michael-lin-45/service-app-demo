package com.bankdemo.jiuwen.workflow;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/** Account-only observation seam for the existing routed request and graph pipeline. */
public final class AccountQueryL2Observation {
    private AccountQueryL2Observation() { }

    /**
     * Reuses caller-owned SDK providers. No new exporter, session, turn, Root, model,
     * or Agent/tool metric sample is created here. The graph publisher and admitted
     * input boundary keep ownership of graph evidence and durable Session settlement.
     */
    public static WorkflowBankHandler.Result handle(WorkflowBankPipeline pipeline,
            WorkflowRequestContext request, String locale, Tracer tracer, Logger logger) throws Exception {
        Objects.requireNonNull(pipeline, "pipeline");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(tracer, "tracer");
        var span = tracer.spanBuilder("L2-BILL_ACCOUNT_QUERY").setSpanKind(SpanKind.INTERNAL)
                .setParent(request.observationContext())
                .setAttribute("agent.layer", "L2").setAttribute("agent.name", AccountQueryL2Workflow.INTENT)
                .setAttribute("intent", AccountQueryL2Workflow.INTENT)
                .setAttribute("system.key", request.systemKey()).setAttribute("producer", request.producer())
                .setAttribute("session.id", request.sessionId()).setAttribute("input.turn.id", request.inputTurnId())
                .setAttribute("graph.id", AccountQueryL2Workflow.plan().graphId()).startSpan();
        var observation = OwnedSpanContexts.with(request.observationContext(), span);
        String outcome = "ERROR";
        String runId = null;
        long started = System.nanoTime();
        try (var ignored = observation.makeCurrent()) {
            var result = pipeline.handle(AccountQueryL2Workflow.compiler(), AccountQueryL2Workflow.plan(),
                    AccountQueryL2Workflow.inputs(locale), request.withObservationContext(observation));
            runId = result.runId();
            outcome = businessOutcome(result);
            span.setAttribute("graph.run.id", runId).setAttribute("business.outcome", outcome);
            span.setStatus("COMPLETED".equals(outcome) ? StatusCode.OK : StatusCode.ERROR);
            if (!"COMPLETED".equals(outcome)) throw new Failure(result, outcome);
            return result;
        } catch (Exception failure) {
            // Do not record exception text, account identifiers, balances or user messages.
            span.setStatus(StatusCode.ERROR, "ACCOUNT_QUERY_L2_FAILED");
            throw failure;
        } finally {
            span.setAttribute("business.outcome", outcome);
            if (logger != null) {
                try {
                    var record = logger.logRecordBuilder().setContext(observation).setTimestamp(Instant.now()).setSeverity(Severity.INFO)
                            .setEventName("bank.account.query.completed").setBody("bank.account.query.completed")
                            .setAttribute("system.key", request.systemKey()).setAttribute("producer", request.producer())
                            .setAttribute("session.id", request.sessionId()).setAttribute("turn.id", request.inputTurnId())
                            .setAttribute("intent", AccountQueryL2Workflow.INTENT)
                            .setAttribute("graph.id", AccountQueryL2Workflow.plan().graphId())
                            .setAttribute("business.outcome", outcome)
                            .setAttribute(AttributeKey.longKey("observation.duration_ms"),
                                    Math.max(0L, (System.nanoTime() - started) / 1_000_000));
                    if (runId != null) record.setAttribute("graph.run.id", runId);
                    record.emit();
                } catch (RuntimeException ignored) { /* Observations cannot change business settlement. */ }
            }
            span.end();
        }
    }

    /** Outer input owner settles this failure; a technically completed graph is not business success. */
    public static final class Failure extends RuntimeException {
        private final String outcome;
        private final String code;
        private final String guidance;

        Failure(WorkflowBankHandler.Result result, String outcome) {
            super("ACCOUNT_QUERY_L2_NOT_COMPLETED");
            this.outcome = outcome;
            Map<?, ?> data = Map.of();
            if (result != null && result.output() != null && result.output().getResult() instanceof Map<?, ?> end
                    && end.get("result") instanceof Map<?, ?> envelope && envelope.get("data") instanceof Map<?, ?> value)
                data = value;
            this.code = data.get("errorCode") instanceof String value ? value : "ACCOUNT_RESULT_INVALID";
            this.guidance = data.get("message") instanceof String value ? value : "账户查询未完成，请稍后重试。";
        }

        public String outcome() { return outcome; }
        public String code() { return code; }
        public String guidance() { return guidance; }
    }

    static String businessOutcome(WorkflowBankHandler.Result result) {
        if (result == null || result.output() == null
                || result.output().getState() != com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED
                || !(result.output().getResult() instanceof Map<?, ?> end)
                || !(end.get("result") instanceof Map<?, ?> envelope)
                || !"0".equals(String.valueOf(envelope.get("errCode")))
                || !(envelope.get("data") instanceof Map<?, ?> data)
                || !BankWorkflowBalanceTool.SOURCE_TOOL.equals(data.get("sourceTool"))) return "ERROR";
        return switch (String.valueOf(data.get("status"))) {
            case "COMPLETED" -> "COMPLETED";
            case "FAILED" -> "FAILED";
            case "NOT_EVALUABLE" -> "NOT_EVALUABLE";
            default -> "ERROR";
        };
    }
}
