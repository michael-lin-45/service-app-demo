package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mobileagent.app.banking.BankingPort.WealthFilterFacts;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Emits only typed execution facts from the real Spring recommendation tool call. */
public final class WealthToolProcessFacts implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PRODUCER = "mobile-ai-bank-agent";
    private static final String INSTANCE = UUID.randomUUID().toString();
    private static final String TOOL_CHANNEL = "SPRING_TOOL";
    private static final Set<String> RISK_BRANCHES = Set.of("激进", "保守", "稳健");
    private static volatile Tracer tracer;

    private final Span span;
    private final long startedAt = System.nanoTime();
    private final String invocation;
    private final String toolStartId;

    private WealthToolProcessFacts(Span span) {
        this.span = span;
        invocation = span.getSpanContext().getTraceId() + span.getSpanContext().getSpanId();
        toolStartId = isRecording() ? toolEvent("TOOL_STARTED", "1") : null;
    }

    static void installTracer(Tracer installed) {
        tracer = installed;
    }

    public static WealthToolProcessFacts start(boolean enabled) {
        Tracer current = tracer;
        Span span = enabled && current != null && Span.current().getSpanContext().isValid()
                ? current.spanBuilder("wealth-recommend.query-products").setSpanKind(SpanKind.INTERNAL).startSpan()
                : Span.getInvalid();
        return new WealthToolProcessFacts(span);
    }

    public boolean isRecording() {
        return span.isRecording();
    }

    public void recordRiskBranch(WealthFilterFacts facts) {
        if (!isRecording() || facts == null || facts.riskBranch() == null
                || !RISK_BRANCHES.contains(facts.riskBranch()) || facts.appendedProducts() < 0) return;
        ObjectNode event = record("SPRING_RULE", "RULE_RESULT", "RULE_EVALUATED", "1");
        event.put("rule_id", "SAA_RISK_BRANCH");
        event.put("operator", "BRANCH_TAKEN");
        event.put("result", "BRANCH_TAKEN");
        event.put("cause_record_id", toolStartId);
        scalar(event, "actual", "TEXT", facts.riskBranch());
        ObjectNode data = event.putObject("data");
        scalar(data, "field", "TEXT", "riskLevel");
        scalar(data, "output_count", "INTEGER", Integer.toString(facts.appendedProducts()));
        emit(event);
    }

    public void complete(boolean success) {
        if (isRecording()) toolEvent(success ? "TOOL_COMPLETED" : "TOOL_FAILED", "2");
    }

    private String toolEvent(String kind, String sequence) {
        ObjectNode event = record(TOOL_CHANNEL, "TOOL_EXECUTION", kind, sequence);
        scalar(event.putObject("data"), "name", "TEXT", "query_products");
        emit(event);
        return event.path("record_id").asText();
    }

    private ObjectNode record(String channel, String source, String kind, String sequence) {
        String tuple = JSON.createArrayNode().add(PRODUCER).add(INSTANCE).add(invocation).add(channel).add(sequence).toString();
        return JSON.createObjectNode()
                .put("schema_version", "1").put("record_id", sha256(tuple))
                .put("source_instance_id", INSTANCE).put("invocation_id", invocation)
                .put("source_channel", channel).put("source_kind", source).put("record_kind", kind)
                .put("source_sequence", sequence).put("summary_code", kind)
                .put("offset_basis", "INVOCATION_START").put("clock_id", "monotonic-nanos")
                .put("offset_ms", Long.toString(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)));
    }

    private static void scalar(ObjectNode parent, String key, String type, String value) {
        parent.putObject(key).put("type", type).put("value", value);
    }

    private void emit(ObjectNode event) {
        span.addEvent("obs.process.record.v1",
                Attributes.of(AttributeKey.stringKey("obs.process.payload"), event.toString()));
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override
    public void close() {
        span.end();
    }
}
