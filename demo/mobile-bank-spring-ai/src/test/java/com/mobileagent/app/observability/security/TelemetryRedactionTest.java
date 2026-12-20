package com.mobileagent.app.observability.security;

import java.util.Map;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.spi.FilterReply;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TelemetryRedactionTest {

    private static final String PROMPT_CANARY = "PROMPT_CANARY_NEVER_EXPORT";

    @Test
    void structuredPolicyDropsContentFieldsAndMasksBankIdentifiers() {
        RedactionService service = new RedactionService(DataClassificationPolicy.bankDefaults());

        assertThat(service.sanitizeSpanAttribute("ai.io.prompt", PROMPT_CANARY)).isEmpty();
        assertThat(service.sanitizeSpanAttribute("ai.io.response", PROMPT_CANARY)).isEmpty();
        assertThat(service.sanitizeSpanAttribute("rag.query", PROMPT_CANARY)).isEmpty();
        assertThat(service.sanitizeSpanAttribute("agent.layer", "L2")).contains("L2");
        assertThat(service.sanitizeSpanAttribute("session.id", "session-demo-1")).contains("session-demo-1");
        assertThat(service.sanitizeSpanAttribute("user.id", "ui-user-1")).contains("ui-user-1");
        assertThat(service.redactFreeText(
                "卡号6222021234567890，手机13812345678，身份证110101199001011234"))
                .doesNotContain("6222021234567890", "13812345678", "110101199001011234")
                .contains("7890", "138****5678", "1234");
    }

    @Test
    void timestampAttributesKeepRawEpochForRun003AndRun004Computation() {
        RedactionService service = new RedactionService(DataClassificationPolicy.bankDefaults());

        // llm.first_token_time（epoch ms）是 RUN-003/RUN-004 时延计算的数据源，
        // 属技术时间戳，不适用长标识符打码
        assertThat(service.sanitizeSpanAttribute("llm.first_token_time", "1788508446081"))
                .contains("1788508446081");
        assertThat(service.sanitizeSpanAttribute("e2e.first_visible_time", "1788508446081"))
                .contains("1788508446081");

        // 非时间戳 key 的长数字（卡号等）仍被打码
        assertThat(service.sanitizeSpanAttribute("session.id", "6222021234567890"))
                .hasValueSatisfying(v -> assertThat(v).doesNotContain("6222021234567890"));
    }

    @Test
    void exportedSpanReceivesOnlyTheAllowlistedProjection() {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        try (SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build()) {
            Tracer tracer = provider.get("redaction-test");
            Span span = tracer.spanBuilder("safe-span").startSpan();
            RedactingObservationHandler handler = new RedactingObservationHandler(
                    new RedactionService(DataClassificationPolicy.bankDefaults()));

            handler.setAttribute(span, "ai.io.prompt", PROMPT_CANARY);
            handler.setAttribute(span, "agent.layer", "L2");
            handler.setAttribute(span, "model.name", "qwen-plus");
            handler.setAttribute(span, "unknown.object", Map.of("raw", PROMPT_CANARY));
            span.end();

            var attributes = exporter.getFinishedSpanItems().get(0).getAttributes().asMap();
            assertThat(attributes.values()).noneMatch(value -> String.valueOf(value).contains(PROMPT_CANARY));
            assertThat(attributes.values()).contains("L2", "qwen-plus");
        } finally {
            exporter.close();
        }
    }

    @Test
    void logFilterRejectsBodyBearingMessagesButKeepsIdentifierOnlyEvents() {
        RedactingLogFilter filter = new RedactingLogFilter();
        filter.start();

        LoggingEvent unsafe = new LoggingEvent();
        unsafe.setLevel(Level.INFO);
        unsafe.setMessage("[GraphExec] input=" + PROMPT_CANARY);
        LoggingEvent safe = new LoggingEvent();
        safe.setLevel(Level.INFO);
        safe.setMessage("Session event delivered: eventId=event-1, status=200");
        LoggingEvent unsafeThrowable = new LoggingEvent();
        unsafeThrowable.setLevel(Level.ERROR);
        unsafeThrowable.setMessage("Model call failed");
        unsafeThrowable.setThrowableProxy(new ThrowableProxy(
                new IllegalStateException("provider echoed " + PROMPT_CANARY)));
        LoggingEvent unsafeNestedThrowable = new LoggingEvent();
        unsafeNestedThrowable.setLevel(Level.ERROR);
        unsafeNestedThrowable.setMessage("Model call failed safely");
        unsafeNestedThrowable.setThrowableProxy(new ThrowableProxy(
                new IllegalStateException("outer safe message",
                        new IllegalArgumentException("nested provider echoed " + PROMPT_CANARY))));
        LoggingEvent safeThrowable = new LoggingEvent();
        safeThrowable.setLevel(Level.ERROR);
        safeThrowable.setMessage("Provider call failed: type=timeout");
        safeThrowable.setThrowableProxy(new ThrowableProxy(
                new IllegalStateException("request timed out")));

        assertThat(filter.decide(unsafe)).isEqualTo(FilterReply.DENY);
        assertThat(filter.decide(unsafeThrowable)).isEqualTo(FilterReply.DENY);
        assertThat(filter.decide(unsafeNestedThrowable)).isEqualTo(FilterReply.DENY);
        assertThat(filter.decide(safe)).isEqualTo(FilterReply.NEUTRAL);
        assertThat(filter.decide(safeThrowable)).isEqualTo(FilterReply.NEUTRAL);
    }
}
