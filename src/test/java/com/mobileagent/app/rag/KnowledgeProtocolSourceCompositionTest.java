package com.mobileagent.app.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.ChunkType;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.WorkflowOutput;
import com.mobileagent.app.infrastructure.SseOutputAdapter;
import com.mobilebank.contract.KnowledgeEvidence;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class KnowledgeProtocolSourceCompositionTest {
    private final ObjectMapper json = new ObjectMapper();

    private Map<String, Object> source() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("retrievalOutcome", "HIT"); value.put("businessOutcome", "HIT");
        value.put("knowledgeVersion", "fixture-index-v9"); value.put("evidenceSource", "RAG_KNOWLEDGE_BASE");
        value.put("references", List.of(Map.of("documentId", "product:WLB-WJ", "productCode", "WLB-WJ", "sourceVersion", "fixture-document-v2")));
        value.put("evidenceText", "FORBIDDEN_FIXTURE_BODY"); value.put("userId", "FORBIDDEN_FIXTURE_ID");
        return value;
    }

    @Test void actualJsonAggregationAndDtoRoundtripPreserveSafeSource() throws Exception {
        var terminal = StreamChunk.complete("WEALTH_INTERPRET", null).withKnowledgeEvidence(source());
        var output = (WorkflowOutput) new SseOutputAdapter(json).toJson(Flux.just(
                StreamChunk.chunk("WEALTH_INTERPRET", "existing-part-1"),
                StreamChunk.chunk("WEALTH_INTERPRET", "existing-part-2"), terminal));
        assertEquals("existing-part-1existing-part-2", output.getContent());
        assertEquals(KnowledgeEvidence.project(source()), output.getKnowledgeEvidence());
        var decoded = json.readValue(json.writeValueAsString(output), WorkflowOutput.class);
        var roundtrip = StreamChunk.fromWorkflowOutput(decoded);
        assertEquals(output.getKnowledgeEvidence(), roundtrip.getKnowledgeEvidence());
        assertEquals(ChunkType.COMPLETE, roundtrip.getType());
        assertFalse(json.writeValueAsString(roundtrip).contains("FORBIDDEN"));
    }

    @Test void existingCardCompositionIsKeptWhenThatInFlightApiIsPresent() throws Exception {
        var terminal = StreamChunk.complete("WEALTH_INTERPRET", null).withKnowledgeEvidence(source());
        var cards = List.of(Map.<String, Object>of("kind", "products", "fixture", "existing-card"));
        // The same committed protocol test also runs on a clean HEAD without the unrelated card patch.
        // Verify the current worktree composition when its existing API is present, without owning that patch.
        try {
            var builder = terminal.toBuilder();
            builder.getClass().getMethod("cards", List.class).invoke(builder, cards);
            terminal = (StreamChunk) builder.getClass().getMethod("build").invoke(builder);
        } catch (NoSuchMethodException cleanHeadWithoutCardPatch) {
            assertNotNull(terminal.getKnowledgeEvidence());
            return;
        }
        var output = (WorkflowOutput) new SseOutputAdapter(json).toJson(Flux.just(
                StreamChunk.chunk("WEALTH_INTERPRET", "existing-content"), terminal));
        assertEquals(cards, output.getClass().getMethod("getCards").invoke(output));
        var roundtrip = StreamChunk.fromWorkflowOutput(output);
        assertEquals(cards, roundtrip.getClass().getMethod("getCards").invoke(roundtrip));
        assertEquals(terminal.getKnowledgeEvidence(), roundtrip.getKnowledgeEvidence());
    }

    @Test void processOrNonCompletedEventsDoNotPublishKnowledge() throws Exception {
        for (var type : ChunkType.values()) if (type != ChunkType.COMPLETE) {
            var chunk = StreamChunk.builder().type(type).intent("WEALTH_INTERPRET")
                    .knowledgeEvidence(source()).build();
            assertFalse(json.readTree(json.writeValueAsString(chunk)).has("knowledgeEvidence"), type.name());
        }
        var legacy = StreamChunk.complete("WEALTH_INTERPRET", "existing-content");
        assertFalse(json.readTree(json.writeValueAsString(legacy)).has("knowledgeEvidence"));
    }

    @Test void rejectedMetadataDoesNotChangeBusinessContentOrCompletion() throws Exception {
        var invalid = source();
        invalid.put("references", List.of(Map.of("documentId", "product:WLB-WJ", "productCode", "WLB-WJ", "sourceVersion", "fixture-v1"),
                Map.of("documentId", "product:WLB", "productCode", "WLB", "sourceVersion", "fixture-v1")));
        var chunk = StreamChunk.complete("WEALTH_INTERPRET", "existing-content").withKnowledgeEvidence(invalid);
        assertEquals("existing-content", chunk.getContent());
        assertEquals(ChunkType.COMPLETE, chunk.getType());
        assertNull(chunk.getKnowledgeEvidence());
        assertFalse(json.readTree(json.writeValueAsString(chunk)).has("knowledgeEvidence"));
        assertEquals("", KnowledgeEvidence.footnote(invalid, false));
    }
}
