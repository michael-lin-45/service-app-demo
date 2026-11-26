package com.bankdemo.jiuwen.workflow;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.UsageMetadata;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import java.util.List;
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
}
