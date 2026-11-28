package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class WorkflowRoutingResponseTest {
    @Test void pendingBareCancellationReachesContextClassifierWithoutAnOrchestrationDetour() {
        Model model = mock(Model.class);
        when(model.invoke(any(List.class))).thenReturn(CompletableFuture.completedFuture(AssistantMessage.builder()
                .content("{\"route_type\":\"CANCEL\"}").build()));
        try (var exporter = InMemorySpanExporter.create(); var provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var router = new BankLayeredIntentRouter(() -> model, provider.get("test"),
                    Map.of("WEALTH", Set.of("基金"), "BILL", Set.of("余额")),
                    Map.of("WEALTH", Set.of("WEALTH_INTERPRET"), "BILL", Set.of("BILL_ACCOUNT_QUERY"),
                            "ORCHESTRATION", Set.of("ORCHESTRATION")));
            var result = router.route("取消", new BankLayeredIntentRouter.Context("WEALTH_INTERPRET", "WEALTH",
                    "请提供需要解读的产品名称或产品代码。", List.of()));
            assertEquals("WEALTH", result.domain());
            assertEquals(BankLayeredIntentRouter.ContextDecision.CANCEL, result.contextDecision());
            assertEquals("WEALTH_INTERPRET", result.intent().name());
            verify(model, times(1)).invoke(any(List.class));
            assertFalse(exporter.getFinishedSpanItems().stream().anyMatch(s -> s.getName().equals("L1-SubGraphRouter")));
            var domain = exporter.getFinishedSpanItems().stream().filter(s -> s.getName().equals("L0-DomainRouter")).findFirst().orElseThrow();
            assertEquals("slot_fill", domain.getAttributes().get(AttributeKey.stringKey("routing.mode")));
        }
    }

    @Test void pendingBusinessDoesNotSwallowAnExplicitOtherDomainOrAPlanningRequest() {
        Model model = mock(Model.class);
        var router = new BankLayeredIntentRouter(() -> model, io.opentelemetry.api.GlobalOpenTelemetry.getTracer("test"),
                Map.of("WEALTH", Set.of("基金"), "BILL", Set.of("余额")),
                Map.of("WEALTH", Set.of("WEALTH_INTERPRET"), "BILL", Set.of("BILL_ACCOUNT_QUERY"),
                        "ORCHESTRATION", Set.of("ORCHESTRATION")));
        var pending = new BankLayeredIntentRouter.Context("WEALTH_INTERPRET", "WEALTH", "请提供产品代码。", List.of());
        when(model.invoke(any(List.class))).thenReturn(CompletableFuture.completedFuture(AssistantMessage.builder()
                .content("{\"intent_name\":\"BILL_ACCOUNT_QUERY\",\"rewritten_input\":\"查余额\"}").build()));
        var switched = router.route("查余额", pending);
        assertEquals("BILL", switched.domain());
        assertEquals(BankLayeredIntentRouter.ContextDecision.SWITCH, switched.contextDecision());
        when(model.invoke(any(List.class))).thenReturn(CompletableFuture.completedFuture(AssistantMessage.builder()
                .content("{\"domain\":\"ORCHESTRATION\"}").build()));
        assertEquals("ORCHESTRATION", router.domain("帮我做一个规划", pending));
    }

    @Test void ordinaryJsonFormsMatchTheSpringExtractionContract() {
        String object = "{\"intent_name\":\"WEALTH_FILTER\",\"rewritten_input\":\"看看有什么理财产品\"}";
        for (String response : List.of(object, "```json\n" + object + "\n```", "```\n" + object + "\n```",
                "识别结果：\n```json\n" + object + "\n```"))
            assertEquals("WEALTH_FILTER", BankLayeredIntentRouter.parseResponse(response).path("intent_name").asText());
    }

    @Test void emptyNonObjectAndMalformedContentStayFailures() {
        assertEquals("EMPTY_CONTENT", assertThrows(IllegalArgumentException.class,
                () -> BankLayeredIntentRouter.parseResponse(" \n")).getMessage());
        for (String response : List.of("null", "[]", "\"WEALTH_FILTER\""))
            assertEquals("NOT_OBJECT", assertThrows(IllegalArgumentException.class,
                    () -> BankLayeredIntentRouter.parseResponse(response)).getMessage());
        assertEquals("MALFORMED_JSON", assertThrows(IllegalArgumentException.class,
                () -> BankLayeredIntentRouter.parseResponse("{broken")).getMessage());
    }

    @Test void anEmptyOrdinaryResponseRecordsTheStageWithoutUsingReasoningAsIntent() {
        Model model = mock(Model.class);
        when(model.invoke(any(List.class))).thenReturn(CompletableFuture.completedFuture(AssistantMessage.builder()
                .content("").reasoningContent("private reasoning must not become a route").finishReason("stop").build()));
        try (var exporter = InMemorySpanExporter.create(); var provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var router = new BankLayeredIntentRouter(() -> model, provider.get("test"),
                    Map.of("WEALTH", Set.of("理财")), Map.of("WEALTH", Set.of("WEALTH_FILTER")));
            assertEquals("ROUTING_EMPTY_RESPONSE", assertThrows(WorkflowAgentHost.Failure.class, () -> router.route("看看有什么理财产品",
                    new BankLayeredIntentRouter.Context(null, null, null, List.of()))).getMessage());
            var span = exporter.getFinishedSpanItems().stream().filter(s -> s.getName().equals("layered-routing.model"))
                    .findFirst().orElseThrow();
            assertEquals("PARSING", span.getAttributes().get(AttributeKey.stringKey("routing.model.stage")));
            assertEquals("EMPTY_CONTENT", span.getAttributes().get(AttributeKey.stringKey("routing.parse.outcome")));
            assertEquals("BLANK", span.getAttributes().get(AttributeKey.stringKey("gen_ai.response.content.state")));
            assertNull(span.getAttributes().get(AttributeKey.stringKey("ai.io.response")));
            assertFalse(span.getAttributes().toString().contains("private reasoning"));
            assertEquals(io.opentelemetry.api.trace.StatusCode.ERROR, span.getStatus().getStatusCode());
            verify(model, times(2)).invoke(any(List.class));
        }
    }

    @Test void actualRouteStagesExportSpringIntentKeysWithTheSameParentTrace() {
        Model model = mock(Model.class);
        when(model.invoke(any(List.class))).thenReturn(CompletableFuture.completedFuture(AssistantMessage.builder()
                .content("{\"intent_name\":\"WEALTH_FILTER\",\"rewritten_input\":\"看看有什么理财产品\"}").build()));
        try (var exporter = InMemorySpanExporter.create(); var provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var tracer = provider.get("test");
            var root = tracer.spanBuilder("input").startSpan();
            try (var scope = root.makeCurrent()) {
                var router = new BankLayeredIntentRouter(() -> model, tracer,
                        Map.of("WEALTH", Set.of("理财")), Map.of("WEALTH", Set.of("WEALTH_FILTER")));
                assertEquals("WEALTH_FILTER", router.route("看看有什么理财产品",
                        new BankLayeredIntentRouter.Context(null, null, null, List.of())).intent().name());
            } finally { root.end(); }
            var spans = exporter.getFinishedSpanItems();
            for (var expected : Map.of("L0-DomainRouter", "WEALTH", "L1-ContextRouter", "SWITCH",
                    "L1-SubGraphRouter", "WEALTH_FILTER").entrySet()) {
                var span = spans.stream().filter(s -> s.getName().equals(expected.getKey())).findFirst().orElseThrow();
                assertEquals(expected.getValue(), span.getAttributes().get(AttributeKey.stringKey("intent")));
                assertEquals(root.getSpanContext().getSpanId(), span.getParentSpanId());
            }
            assertTrue(spans.stream().allMatch(s -> s.getTraceId().equals(root.getSpanContext().getTraceId())));
            var modelSpan = spans.stream().filter(s -> s.getName().equals("layered-routing.model")).findFirst().orElseThrow();
            assertEquals("L1-LLM2", modelSpan.getAttributes().get(AttributeKey.stringKey("agent.layer")));
        }
    }

    @Test void unqualifiedFundCodeUsesL0ThenSelectsWealthInterpretation() {
        Model model = mock(Model.class);
        when(model.invoke(any(List.class))).thenReturn(
                CompletableFuture.completedFuture(AssistantMessage.builder().content("{\"domain\":\"WEALTH\"}").build()),
                CompletableFuture.completedFuture(AssistantMessage.builder().content(
                        "{\"intent_name\":\"WEALTH_INTERPRET\",\"rewritten_input\":\"519066怎么样？\"}").build()));
        try (var exporter = InMemorySpanExporter.create(); var provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var router = new BankLayeredIntentRouter(() -> model, provider.get("test"),
                    Map.of("WEALTH", Set.of("基金"), "BILL", Set.of("余额")),
                    Map.of("WEALTH", Set.of("WEALTH_INTERPRET"), "BILL", Set.of("BILL_ACCOUNT_QUERY"),
                            "ORCHESTRATION", Set.of("ORCHESTRATION")));
            var result = router.route("519066怎么样？",
                    new BankLayeredIntentRouter.Context(null, null, null, List.of()));

            assertEquals("WEALTH", result.domain());
            assertEquals(BankLayeredIntentRouter.ContextDecision.SWITCH, result.contextDecision());
            assertEquals("WEALTH_INTERPRET", result.intent().name());
            assertEquals("519066怎么样？", result.intent().rewrittenInput());
            @SuppressWarnings("unchecked") ArgumentCaptor<List<BaseMessage>> messages = ArgumentCaptor.forClass(List.class);
            verify(model, times(2)).invoke(messages.capture());
            assertTrue(messages.getAllValues().get(0).get(0).getContentAsString().contains("519066怎么样"));

            var spans = exporter.getFinishedSpanItems();
            var domain = spans.stream().filter(s -> s.getName().equals("L0-DomainRouter")).findFirst().orElseThrow();
            assertEquals("llm", domain.getAttributes().get(AttributeKey.stringKey("routing.mode")));
            assertEquals("WEALTH", domain.getAttributes().get(AttributeKey.stringKey("routing.domain")));
            assertTrue(spans.stream().anyMatch(s -> s.getName().equals("L1-SubGraphRouter")
                    && "WEALTH_INTERPRET".equals(s.getAttributes().get(AttributeKey.stringKey("intent")))));
        }
    }

    @Test void bareProductCodeFollowUpUsesSlotFillThenL1Follow() {
        Model model = mock(Model.class);
        when(model.invoke(any(List.class))).thenReturn(CompletableFuture.completedFuture(AssistantMessage.builder()
                .content("{\"route_type\":\"FOLLOW\"}").build()));
        try (var exporter = InMemorySpanExporter.create(); var provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var router = new BankLayeredIntentRouter(() -> model, provider.get("test"),
                    Map.of("WEALTH", Set.of("基金"), "BILL", Set.of("余额")),
                    Map.of("WEALTH", Set.of("WEALTH_INTERPRET"), "BILL", Set.of("BILL_ACCOUNT_QUERY"),
                            "ORCHESTRATION", Set.of("ORCHESTRATION")));
            var context = new BankLayeredIntentRouter.Context("WEALTH_INTERPRET", "WEALTH",
                    "请提供需要解读的产品代码。", List.of("请解读一只基金"));
            var result = router.route("519066", context);

            assertEquals("WEALTH", result.domain());
            assertEquals(BankLayeredIntentRouter.ContextDecision.FOLLOW, result.contextDecision());
            assertEquals("WEALTH_INTERPRET", result.intent().name());
            assertEquals("519066", result.intent().rewrittenInput());
            verify(model, times(1)).invoke(any(List.class));

            var spans = exporter.getFinishedSpanItems();
            var domain = spans.stream().filter(s -> s.getName().equals("L0-DomainRouter")).findFirst().orElseThrow();
            assertEquals("slot_fill", domain.getAttributes().get(AttributeKey.stringKey("routing.mode")));
            assertEquals("WEALTH", domain.getAttributes().get(AttributeKey.stringKey("routing.domain")));
            var contextSpan = spans.stream().filter(s -> s.getName().equals("L1-ContextRouter")).findFirst().orElseThrow();
            assertEquals("FOLLOW", contextSpan.getAttributes().get(AttributeKey.stringKey("routing.decision")));
            assertFalse(spans.stream().anyMatch(s -> s.getName().equals("L1-SubGraphRouter")));
        }
    }
}
