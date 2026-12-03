package com.bankdemo.jiuwen.workflow;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.exception.PermanentModelError;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.UsageMetadata;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WorkflowModelObservationTest {
    @Test void onlyTheTypedProviderContextLimitIsAttributed() {
        var contextLimit = new PermanentModelError(StatusCode.MODEL_CONTEXT_LENGTH_EXCEEDED);
        var genericFailure = new PermanentModelError(StatusCode.MODEL_CALL_FAILED);

        assertTrue(WorkflowModelObservation.contextLimit(new IllegalStateException("routing failed", contextLimit)));
        assertFalse(WorkflowModelObservation.contextLimit(genericFailure));
        assertFalse(WorkflowModelObservation.contextLimit(new IllegalArgumentException("context_length_exceeded")));
    }

    @Test void modelIoUsesExistingMaskingAndDoesNotInventMissingTokens() {
        try(var exporter=InMemorySpanExporter.create();var provider=SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var span=provider.get("test").spanBuilder("model").startSpan();
            WorkflowModelObservation.request(span,mock(Model.class),List.of(new UserMessage("电话13812345678 产品519066")));
            WorkflowModelObservation.response(span,AssistantMessage.builder().content("资料不足").build());
            span.end();
            var attributes=exporter.getFinishedSpanItems().get(0).getAttributes();
            assertFalse(attributes.get(AttributeKey.stringKey("ai.io.prompt")).contains("13812345678"));
            assertTrue(attributes.get(AttributeKey.stringKey("ai.io.prompt")).contains("519066"));
            assertNull(attributes.get(AttributeKey.longKey("gen_ai.usage.input_tokens")));
        }
    }
    @Test void onlyPresentProviderUsageIsExported() {
        try(var exporter=InMemorySpanExporter.create();var provider=SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var span=provider.get("test").spanBuilder("model").startSpan();
            var metadata=new UsageMetadata();
            metadata.setProviderTokenUsage(new UsageMetadata.ProviderTokenUsage("test-version","test-response","PRESENT",12L,"MISSING",null));
            WorkflowModelObservation.response(span,AssistantMessage.builder().content("说明").usageMetadata(metadata).build());
            span.end();
            var attributes=exporter.getFinishedSpanItems().get(0).getAttributes();
            assertEquals(12L,attributes.get(AttributeKey.longKey("gen_ai.usage.input_tokens")));
            assertNull(attributes.get(AttributeKey.longKey("gen_ai.usage.output_tokens")));
        }
    }


    @Test void reasoningContentOnlyEmitsPresenceWhenCaptureIsEnabled() throws Exception {
        try(var exporter=InMemorySpanExporter.create();var provider=SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var span=provider.get("bank-workflow", "1.0.0").spanBuilder("model").startSpan();
            WorkflowModelObservation.request(span,mock(Model.class),List.of(new UserMessage("查询余额")));
            WorkflowModelObservation.response(span,AssistantMessage.builder()
                    .content("普通回复")
                    .reasoningContent("\uFEFF分析手机13800138000与密钥sk-secret123456\r\n继续")
                    .build());
            span.end();
            var spanData=exporter.getFinishedSpanItems().get(0);
            assertEquals("普通回复", spanData.getAttributes().get(AttributeKey.stringKey("ai.io.response")).replace("[ASSISTANT] ", ""));
            assertFalse(spanData.getAttributes().toString().contains("13800138000"));
            assertFalse(spanData.getAttributes().toString().contains("sk-secret123456"));
            var events=spanData.getEvents().stream().filter(e->"obs.process.record.v1".equals(e.getName())).toList();
            assertEquals(captureEnabled() ? 1 : 0, events.size());
            if (!captureEnabled()) return;

            String wire = events.get(0).getAttributes().get(AttributeKey.stringKey("obs.process.payload"));
            var payload = new ObjectMapper().readTree(wire);
            assertEquals("JIUWEN_MODEL", payload.path("source_channel").asText());
            assertEquals("MODEL_STAGE", payload.path("source_kind").asText());
            assertEquals(span.getSpanContext().getTraceId() + span.getSpanContext().getSpanId(),
                    payload.path("invocation_id").asText());
            assertPresenceOnly(wire);
        }
    }

    @Test void blankOrAbsentReasoningDoesNotEmitCotEventAndMetadataFallbackWorks() throws Exception {
        try(var exporter=InMemorySpanExporter.create();var provider=SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var blankSpan=provider.get("bank-workflow", "1.0.0").spanBuilder("model").startSpan();
            WorkflowModelObservation.response(blankSpan,AssistantMessage.builder().content("ok").reasoningContent("   \n\t ").build());
            blankSpan.end();
            assertTrue(exporter.getFinishedSpanItems().get(0).getEvents().isEmpty());

            var metaSpan=provider.get("bank-workflow", "1.0.0").spanBuilder("model").startSpan();
            WorkflowModelObservation.response(metaSpan,AssistantMessage.builder()
                    .content("ok").metadata(Map.of("reasoning", "从metadata提取的思考")).build());
            metaSpan.end();
            var events=exporter.getFinishedSpanItems().get(1).getEvents();
            assertEquals(captureEnabled() ? 1 : 0, events.size());
            if (captureEnabled()) {
                String wire = events.get(0).getAttributes().get(AttributeKey.stringKey("obs.process.payload"));
                assertFalse(wire.contains("从metadata提取的思考"));
                assertPresenceOnly(wire);
            }
        }
    }

    @Test void oversizedReasoningCannotReachTheOrdinaryEvent() throws Exception {
        try(var exporter=InMemorySpanExporter.create();var provider=SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var span=provider.get("bank-workflow", "1.0.0").spanBuilder("model").startSpan();
            String longReasoning="思维链段落🚀".repeat(600);
            WorkflowModelObservation.response(span,AssistantMessage.builder().content("ok").reasoningContent(longReasoning).build());
            span.end();
            var events = exporter.getFinishedSpanItems().get(0).getEvents();
            assertEquals(captureEnabled() ? 1 : 0, events.size());
            if (captureEnabled()) {
                String wire = events.get(0).getAttributes().get(AttributeKey.stringKey("obs.process.payload"));
                assertTrue(wire.getBytes(StandardCharsets.UTF_8).length <= 8 * 1024);
                assertFalse(wire.contains("思维链段落"));
                assertPresenceOnly(wire);
            }
        }
    }

    static boolean captureEnabled() {
        return !"false".equalsIgnoreCase(System.getenv("OBS_REASONING_CAPTURE_ENABLED"));
    }

    private static void assertPresenceOnly(String wire) throws Exception {
        var data = new ObjectMapper().readTree(wire).path("data");
        assertEquals("METADATA_ONLY", data.path("content_state").path("value").asText());
        assertEquals(1, data.path("observed_fragments").path("value").asInt());
        assertEquals(2, data.size());
    }
}
