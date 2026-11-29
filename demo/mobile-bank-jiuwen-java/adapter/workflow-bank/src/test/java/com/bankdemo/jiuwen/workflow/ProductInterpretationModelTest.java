package com.bankdemo.jiuwen.workflow;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ProductInterpretationModelTest {
    @Test
    void sendsVerifiedEvidenceToModelAndKeepsOriginalCitation() {
        Model model = mock(Model.class);
        when(model.invoke(any(List.class))).thenReturn(CompletableFuture.completedFuture(
                AssistantMessage.builder().content("解读补充").build()));
        try (var exporter = InMemorySpanExporter.create();
             var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            Tracer tracer = provider.get("product-test");
            var citation = Map.of("documentId", "product:519066", "sourceVersion", "v1");
            var original = Map.<String, Object>of("errCode", 0, "data", Map.of(
                    "status", "COMPLETED", "message", "产品依据 [product:519066]", "ragEvidence", citation));
            var result = new ProductInterpretationModel(() -> model, tracer).explain(original, "基金怎么样？");
            var data = (Map<?, ?>) result.get("data");
            assertEquals(citation, data.get("ragEvidence"));
            assertEquals("产品依据 [product:519066]\n\n解读补充", data.get("message"));
            @SuppressWarnings("unchecked") ArgumentCaptor<List<BaseMessage>> messages = ArgumentCaptor.forClass(List.class);
            verify(model).invoke(messages.capture());
            assertTrue(messages.getValue().get(1).getContentAsString().contains("产品依据 [product:519066]"));
            assertTrue(messages.getValue().get(1).getContentAsString().contains("基金怎么样？"));
            assertEquals("product.interpret.model", exporter.getFinishedSpanItems().get(0).getName());
        }
    }

    @Test
    void noVerifiedEvidenceDoesNotCallModel() {
        Model model = mock(Model.class);
        var result = Map.<String, Object>of("data", Map.of("status", "WAITING_SOURCE"));
        var component = new ProductInterpretationModel(() -> model, io.opentelemetry.api.GlobalOpenTelemetry.getTracer("test"));
        assertSame(result, component.explain(result, "基金怎么样？"));
        verifyNoInteractions(model);
    }

    @Test
    void modelFailureDoesNotFabricateSuccess() {
        Model model = mock(Model.class);
        when(model.invoke(any(List.class))).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("offline")));
        var result = Map.<String, Object>of("data", Map.of("status", "COMPLETED", "message", "依据",
                "ragEvidence", Map.of("documentId", "product:519066")));
        var component = new ProductInterpretationModel(() -> model, io.opentelemetry.api.GlobalOpenTelemetry.getTracer("test"));
        var output = (Map<?, ?>) component.explain(result, "基金怎么样？").get("data");
        assertEquals("UNAVAILABLE", output.get("interpretationSource"));
        assertEquals("ERROR", output.get("interpretationStatus"));
        assertEquals(((Map<?, ?>) result.get("data")).get("ragEvidence"), output.get("ragEvidence"));
    }
}
