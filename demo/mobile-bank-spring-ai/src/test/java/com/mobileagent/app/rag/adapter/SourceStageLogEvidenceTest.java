package com.mobileagent.app.rag.adapter;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.observability.security.RedactingLogFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SourceStageLogEvidenceTest {
    private final ObjectMapper json = new ObjectMapper();
    private Logger logger;
    private boolean priorAdditive;
    private ListAppender<ILoggingEvent> raw;
    private ListAppender<ILoggingEvent> filtered;

    @BeforeEach void captureActualGuardChain() {
        logger = (Logger) LoggerFactory.getLogger(SimpleVectorStoreDocumentRetriever.class);
        priorAdditive = logger.isAdditive();
        logger.setAdditive(false);
        raw = new ListAppender<>(); raw.start(); logger.addAppender(raw);
        filtered = new ListAppender<>();
        var guard = new RedactingLogFilter(); guard.start(); filtered.addFilter(guard);
        filtered.start(); logger.addAppender(filtered);
    }

    @AfterEach void restoreLogger() {
        logger.detachAppender(raw); logger.detachAppender(filtered);
        raw.stop(); filtered.stop(); logger.setAdditive(priorAdditive);
    }

    private Document document(String code, Double score) {
        return Document.builder().id("product:" + code).text("declared fixture body")
                .metadata(Map.of("product_code", code, "source_version", "fixture-document-v1"))
                .score(score).build();
    }

    private VectorStore store(List<Document> documents, RuntimeException failure, AtomicInteger calls) {
        return (VectorStore) Proxy.newProxyInstance(VectorStore.class.getClassLoader(), new Class<?>[]{VectorStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("similaritySearch")) {
                        calls.incrementAndGet();
                        if (failure != null) throw failure;
                        return documents;
                    }
                    if (method.getName().equals("toString")) return "DECLARED_COMPONENT_VECTOR_SOURCE";
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private SimpleVectorStoreDocumentRetriever retriever(List<Document> docs) {
        return new SimpleVectorStoreDocumentRetriever(store(docs, null, new AtomicInteger()), "fixture-index-v1");
    }

    private static List<ILoggingEvent> stages(ListAppender<ILoggingEvent> appender) {
        return appender.list.stream().filter(e -> e.getFormattedMessage().startsWith("rag.source.stage ")).toList();
    }

    private JsonNode stage(int index) throws Exception {
        String message = stages(raw).get(index).getFormattedMessage();
        assertTrue(message.startsWith("rag.source.stage {"));
        return json.readTree(message.substring("rag.source.stage ".length()));
    }

    @Test void fullPrecisionBusinessValueSurvivesWhileGuardAcceptsExplicitDisplayEvidence() throws Exception {
        double score = 0.7619123456789012;
        var result = retriever(List.of(document("WLB-WJ", score))).retrieve("稳利宝稳健版", 8);
        assertEquals(Double.doubleToRawLongBits(score), Double.doubleToRawLongBits(result.get(0).getScore()));
        assertEquals(3, stages(raw).size()); assertEquals(3, stages(filtered).size(), () -> stages(raw).get(0).getFormattedMessage());
        assertEquals("VECTOR_INPUT", stage(0).get("stage").asText());
        assertEquals("VECTOR_OUTPUT", stage(1).get("stage").asText());
        assertEquals("POST_ENTITY_AUGMENTATION", stage(2).get("stage").asText());
        var evidence = stage(1).get("documents").get(0).get("rawVectorScoreEvidence");
        assertEquals("FINITE", evidence.get("valueKind").asText());
        assertEquals(0.7619, evidence.get("displayScore").asDouble());
        assertEquals("DECIMAL_SCALE_4_HALF_UP", evidence.get("displayPrecision").asText());
        assertFalse(evidence.get("originalValueExported").asBoolean());
        assertEquals(32, java.util.Base64.getUrlDecoder().decode(evidence.get("canonicalSha256Base64Url").asText()).length);
        assertFalse(stage(2).get("entitySupplemented").asBoolean());
        assertFalse(raw.list.stream().anyMatch(event -> event.getFormattedMessage().contains("稳利宝稳健版")));
    }

    @Test void catalogSupplementRemainsSeparateFromPreAugmentationVectorMembership() throws Exception {
        retriever(List.of(document("WLB", 0.7887))).retrieve("稳利宝稳健版", 8);
        assertEquals(1, stage(1).get("documents").size());
        assertEquals("WLB", stage(1).get("documents").get(0).get("productCode").asText());
        assertTrue(stage(2).get("entitySupplemented").asBoolean());
        var target = stage(2).get("documents").get(1);
        assertEquals("WLB-WJ", target.get("productCode").asText());
        assertEquals("NULL", target.get("rawVectorScoreEvidence").get("valueKind").asText());
        assertEquals(0.0, target.get("businessScoreEvidence").get("displayScore").asDouble());
    }

    @Test void rawNullAndBusinessZeroAreDistinct() throws Exception {
        var result = retriever(List.of(document("WLB-WJ", null))).retrieve("稳利宝稳健版", 8);
        var rawValue = stage(1).get("documents").get(0).get("rawVectorScoreEvidence");
        assertEquals("NULL", rawValue.get("valueKind").asText());
        assertTrue(rawValue.get("displayScore").isNull());
        assertTrue(rawValue.get("canonicalSha256Base64Url").isNull());
        assertEquals(0.0, result.get(0).getScore());
        assertEquals("FINITE", stage(2).get("documents").get(0).get("businessScoreEvidence").get("valueKind").asText());
    }

    @Test void nonFiniteValuesHaveKindsWithoutInventedFiniteDisplayScores() throws Exception {
        for (var value : List.of(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            raw.list.clear(); filtered.list.clear();
            retriever(List.of(document("WLB-WJ", value))).retrieve("稳利宝稳健版", 8);
            var evidence = stage(1).get("documents").get(0).get("rawVectorScoreEvidence");
            String kind = Double.isNaN(value) ? "NAN" : value > 0 ? "POSITIVE_INFINITY" : "NEGATIVE_INFINITY";
            assertEquals(kind, evidence.get("valueKind").asText());
            assertTrue(evidence.get("displayScore").isNull());
            assertFalse(evidence.get("canonicalSha256Base64Url").isNull());
            assertEquals(3, stages(filtered).size());
        }
    }

    @Test void originalVectorFailureIsRethrownAndEmptyQueryDoesNotSearch() throws Exception {
        var failure = new IllegalStateException("DECLARED_FIXTURE_FAILURE");
        var calls = new AtomicInteger();
        var subject = new SimpleVectorStoreDocumentRetriever(store(List.of(), failure, calls), "fixture-index-v1");
        assertTrue(subject.retrieve("", 8).isEmpty()); assertEquals(0, calls.get()); assertTrue(raw.list.isEmpty());
        assertSame(failure, assertThrows(IllegalStateException.class, () -> subject.retrieve("稳利宝稳健版", 8)));
        assertEquals(1, calls.get()); assertEquals(2, stages(raw).size());
        assertEquals("VECTOR_ERROR", stage(1).get("stage").asText());
        assertEquals("IllegalStateException", stage(1).get("errorType").asText());
    }

    @Test void actualGuardStillRejectsSensitiveDocumentIdentifiersAndSecrets() throws Exception {
        for (String code : List.of("6222000000001234", "authorization=fixture")) {
            raw.list.clear(); filtered.list.clear();
            retriever(List.of(document(code, 0.7619123456789012))).retrieve("稳利宝稳健版", 8);
            assertEquals(3, stages(raw).size()); assertEquals(1, stages(filtered).size());
            assertEquals("VECTOR_INPUT", stage(0).get("stage").asText());
            assertFalse(filtered.list.stream().anyMatch(event -> event.getFormattedMessage().contains(code)));
        }
    }
}
