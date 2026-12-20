package com.mobileagent.app.controller;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.observability.BankTurnIdentity;
import com.mobileagent.app.observability.SessionBridge;
import com.mobileagent.app.observability.SpringProductReceipt;
import com.mobileagent.app.observability.session.SessionEvent;
import com.mobileagent.app.rag.RagDocument;
import com.mobileagent.app.rag.RagKnowledgeResult;
import com.mobileagent.app.rag.RagKnowledgeService;
import com.mobileagent.app.rag.RagOutcome;
import com.mobileagent.app.rag.adapter.ProductCatalogDocumentSource;
import com.mobileagent.app.rag.adapter.ProductCatalogRagKnowledgeService;
import com.mobileagent.app.workflow.WealthInterpretGraphConfig;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpringProductReceiptSenderTest {
    private static final String CODE = "519066";
    private static final String DOC = "product:519066";
    private static final String VERSION = "fixture-source-v1";
    private static final String TRACE = "0123456789abcdef0123456789abcdef";
    private static final String SOURCE = "bank.product_receipt.source.";
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    @Test
    void actualNodeCallBindsTraceAndOneOutboxEventWithoutPublishingPrivateFields() throws Exception {
        var events = new ArrayList<SessionEvent>();
        var bridge = new SessionBridge(events::add, null, true);
        var attempt = UUID.randomUUID().toString();
        var capture = bridge.captureProductReceipt(attempt);
        var frozen = new TurnContext.Frozen(attempt, "zh-CN", CODE, List.of(), null, capture);
        var service = mock(RagKnowledgeService.class);
        when(service.retrieve(anyString(), anyString())).thenReturn(hit(CODE, "RAG_KNOWLEDGE_BASE", VERSION));
        var exporter = InMemorySpanExporter.create();
        SpringProductReceipt receipt;
        StreamChunk terminal;
        try (var tracer = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var span = tracer.get("receipt-test").spanBuilder("executeWealthInterpret").startSpan();
            TurnContext.open("session", frozen);
            try (var scope = span.makeCurrent()) {
                terminal = execute(service, attempt);
                receipt = capture.forTerminal(attempt, BankController.productReceiptEvidence(terminal));
            } finally {
                TurnContext.close("session", attempt);
                span.end();
            }
            assertThat(receipt).isNotNull();
            var result = receipt.businessResult();
            var operation = (Map<?, ?>) ((List<?>) result.get("operations")).get(0);
            var attributes = exporter.getFinishedSpanItems().get(0).getAttributes();
            assertThat(attributes.get(AttributeKey.stringKey(SOURCE + "operation_id"))).isEqualTo(operation.get("operation_id"));
            assertThat(attributes.get(AttributeKey.stringKey(SOURCE + "tool_call_id"))).isEqualTo(operation.get("tool_call_id"));
            assertThat(attributes.get(AttributeKey.stringKey(SOURCE + "attempt_id"))).isEqualTo(attempt);
            assertThat(attributes.get(AttributeKey.stringKey(SOURCE + "document_id"))).isEqualTo(DOC);
            assertThat(attributes.get(AttributeKey.stringKey(SOURCE + "source_version"))).isEqualTo(VERSION);
        }
        verify(service, times(1)).retrieve(anyString(), anyString());
        assertThat(JSON.writeValueAsString(terminal)).contains("knowledgeEvidence")
                .doesNotContain("spring-product-op", "spring-product-call", "business_result", "CANARY");
        assertThat(JSON.writeValueAsString(terminal.toWorkflowOutput())).contains("knowledgeEvidence")
                .doesNotContain("spring-product-op", "spring-product-call", "business_result", "CANARY");
        report(bridge, attempt, TRACE, false, "COMPLETED", receipt);
        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.schemaVersion()).isEqualTo("1.2");
            assertThat(event.eventId()).matches("[0-9a-f]{64}");
            assertThat(event.turnId()).isEqualTo("accepted-turn");
            assertThat(event.traceId()).isEqualTo(TRACE);
            assertThat(event.safeProjection()).containsEntry("attempt_id", attempt)
                    .containsEntry("business_result", receipt.businessResult());
        });
        assertThat(JSON.writeValueAsString(events.get(0))).doesNotContain("CANARY");
    }

    @Test
    void catalogSubstitutionDoubleHitMissingVersionWrongDocumentAndEmptyCannotMintReceipt() {
        var typedEnd = StreamChunk.streamingDone("WEALTH_INTERPRET").withKnowledgeEvidence(publicEvidence());
        var end = BankController.productReceiptEvidence(typedEnd);
        for (var value : List.of(hit(CODE, "PRODUCT_CATALOG", VERSION),
                hit(CODE, "RAG_KNOWLEDGE_BASE", null), hit("123456", "RAG_KNOWLEDGE_BASE", VERSION),
                new RagKnowledgeResult(RagOutcome.EMPTY, RagOutcome.EMPTY, List.of(), 0, VERSION, null, Map.of()))) {
            var capture = new SpringProductReceipt.Capture("owned-attempt");
            assertThat(capture.observe(CODE, () -> value)).isSameAs(value);
            assertThat(capture.forTerminal("owned-attempt", end)).isNull();
        }
        var reopened = new SpringProductReceipt.Capture("owned-attempt");
        reopened.observe(CODE, () -> hit(CODE, "RAG_KNOWLEDGE_BASE", VERSION));
        assertThat(reopened.forTerminal("other-attempt", end)).isNull();
        reopened.observe(CODE, () -> hit(CODE, "RAG_KNOWLEDGE_BASE", VERSION));
        assertThat(reopened.forTerminal("owned-attempt", end)).isNull();
    }

    @Test
    void missingFinalEvidenceFallbackAndBridgeGuardsLeaveAPlainEvent() {
        var captured = new SpringProductReceipt.Capture("owned-attempt");
        captured.observe(CODE, () -> hit(CODE, "RAG_KNOWLEDGE_BASE", VERSION));
        var end = StreamChunk.streamingDone("WEALTH_INTERPRET").withKnowledgeEvidence(publicEvidence());
        var receipt = captured.forTerminal("owned-attempt", BankController.productReceiptEvidence(end));
        assertThat(receipt).isNotNull();
        assertThat(BankController.productReceiptEvidence(end.withOutcome("fallback"))).isNull();
        assertThat(BankController.productReceiptEvidence(StreamChunk.error("failure"))).isNull();
        assertThat(captured.forTerminal("owned-attempt", null)).isNull();
        var events = new ArrayList<SessionEvent>();
        var off = new SessionBridge(events::add);
        var on = new SessionBridge(events::add, null, true);
        assertThat(off.captureProductReceipt("owned-attempt")).isNull();
        report(off, "owned-attempt", TRACE, false, "COMPLETED", receipt);
        report(on, "other-attempt", TRACE, false, "COMPLETED", receipt);
        report(on, "owned-attempt", "another-root", false, "COMPLETED", receipt);
        report(on, "owned-attempt", TRACE, true, "COMPLETED", receipt);
        report(on, "owned-attempt", TRACE, false, "CANCELLED", receipt);
        assertThat(events).hasSize(5).allSatisfy(event -> {
            assertThat(event.schemaVersion()).isEqualTo("1.0");
            assertThat(event.safeProjection()).doesNotContainKeys("business_result", "business_result_state");
        });
    }

    private static void report(SessionBridge bridge, String attempt, String rootTrace, boolean rerouted,
            String status, SpringProductReceipt receipt) {
        bridge.reportFrozenSession(BankTurnIdentity.freezeAccepted("session", "accepted-turn", TRACE, rootTrace),
                "request", "rendered", "WEALTH", "path", 0.0, 1L, 0, status, rerouted, "request", null, attempt, receipt);
    }

    @SuppressWarnings("unchecked")
    private static StreamChunk execute(RagKnowledgeService service, String attempt) {
        var provider = (ObjectProvider<RagKnowledgeService>) mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(service);
        var model = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        when(model.prompt().messages(anyList()).stream().chatResponse()).thenReturn(Flux.empty());
        var graph = new WealthInterpretGraphConfig(null, null, null, model, JSON, null, null, provider, true);
        var state = new OverAllState(Map.of("turn.id", attempt));
        Map<String, Object> output = ReflectionTestUtils.invokeMethod(graph, "executeWealthInterpretNode", state);
        return StreamChunk.streamingDone("WEALTH_INTERPRET")
                .withKnowledgeEvidence((Map<?, ?>) output.get("_knowledgeEvidence"));
    }

    private static Map<String, Object> publicEvidence() {
        return Map.of("retrievalOutcome", "HIT", "businessOutcome", "HIT", "evidenceSource", "RAG_KNOWLEDGE_BASE",
                "knowledgeVersion", "test-catalog", "references",
                List.of(Map.of("productCode", CODE, "documentId", DOC, "sourceVersion", VERSION)));
    }

    private static RagKnowledgeResult hit(String product, String source, String version) {
        var metadata = new java.util.HashMap<String, Object>();
        metadata.put(ProductCatalogDocumentSource.METADATA_PRODUCT_CODE, product);
        if (version != null) metadata.put(ProductCatalogDocumentSource.METADATA_SOURCE_VERSION, version);
        var doc = RagDocument.builder().id(DOC).content("CANARY private document text").metadata(metadata).build();
        return new RagKnowledgeResult(RagOutcome.HIT, RagOutcome.HIT, List.of(doc), 1, "test-catalog", null, Map.of(
                ProductCatalogRagKnowledgeService.DIAG_EVIDENCE_SOURCE, source,
                ProductCatalogRagKnowledgeService.DIAG_TARGET_PRODUCT_CODE, CODE));
    }
}
