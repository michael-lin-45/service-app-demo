package com.bankdemo.jiuwen.workflow;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.UsageMetadata;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WorkflowModelObservationTest {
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

    @Test void reasoningContentEmitsGovernedProcessEventWithoutOrdinaryLeakAndRedactsSensitiveText() throws Exception {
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
            assertEquals(1, events.size());
            var payload=new ObjectMapper().readTree(events.get(0).getAttributes().get(AttributeKey.stringKey("obs.process.payload")));
            assertEquals("JIUWEN_MODEL", payload.path("source_channel").asText());
            assertEquals("MODEL_STAGE", payload.path("source_kind").asText());
            assertEquals("READABLE_SUMMARY", payload.path("data").path("content_state").path("value").asText());
            assertEquals("VENDOR_SUMMARY", payload.path("data").path("content_source").path("value").asText());
            String text=payload.path("data").path("content_text").path("value").asText();
            assertEquals("分析手机138****8000与密钥[REDACTED_KEY]\n继续", text);
            assertEquals(sha256(text), payload.path("data").path("content_sha256").path("value").asText());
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
            assertEquals(1, events.size());
            assertTrue(events.get(0).getAttributes().get(AttributeKey.stringKey("obs.process.payload")).contains("从metadata提取的思考"));
        }
    }

    @Test void oversizedReasoningTruncatesCleanlyOnUtf8CodePoints() throws Exception {
        try(var exporter=InMemorySpanExporter.create();var provider=SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var span=provider.get("bank-workflow", "1.0.0").spanBuilder("model").startSpan();
            String longReasoning="思维链段落🚀".repeat(600);
            WorkflowModelObservation.response(span,AssistantMessage.builder().content("ok").reasoningContent(longReasoning).build());
            span.end();
            var event=exporter.getFinishedSpanItems().get(0).getEvents().get(0);
            String rawPayload=event.getAttributes().get(AttributeKey.stringKey("obs.process.payload"));
            assertTrue(rawPayload.getBytes(StandardCharsets.UTF_8).length <= 8 * 1024);
            var payload=new ObjectMapper().readTree(rawPayload);
            String text=payload.path("data").path("content_text").path("value").asText();
            assertTrue(text.getBytes(StandardCharsets.UTF_8).length <= 3800);
            assertEquals(sha256(text), payload.path("data").path("content_sha256").path("value").asText());
        }
    }

    private static String sha256(String text) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }
}
