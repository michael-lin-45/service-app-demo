package com.mobilebank.contract;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeEvidenceTest {
    private static Map<String, Object> positiveEvidence(String productCode) {
        return Map.of(
                "retrievalOutcome", "HIT",
                "businessOutcome", "HIT",
                "knowledgeVersion", "kb-v7",
                "evidenceSource", "RAG_KNOWLEDGE_BASE",
                "references", List.of(Map.of(
                        "documentId", "doc-7",
                        "productCode", productCode,
                        "sourceVersion", "src-v3")));
    }

    @Test
    void positiveEvidenceRequiresAnExpectedProductCode() {
        var evidence = positiveEvidence("WLB-WJ");

        assertThat(KnowledgeEvidence.project(evidence, null)).isNull();
        assertThat(KnowledgeEvidence.project(evidence, " ")).isNull();
        assertThat(KnowledgeEvidence.project(evidence, "WLB-WJ")).isNotNull();
        assertThat(KnowledgeEvidence.project(evidence, "OTHER")).isNull();
    }

    @Test
    void positiveFootnoteRequiresAnExpectedProductCode() {
        var evidence = positiveEvidence("WLB-WJ");

        assertThat(KnowledgeEvidence.footnote(evidence, false)).isEmpty();
        assertThat(KnowledgeEvidence.footnote(evidence, false, "WLB-WJ")).contains("doc-7", "src-v3");
    }

    @Test
    void emptyEvidenceRequiresAnActualEmptyRagRetrieval() {
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("retrievalOutcome", "HIT");
        evidence.put("businessOutcome", "EMPTY");
        evidence.put("knowledgeVersion", "kb-v7");
        evidence.put("evidenceSource", "NONE");
        evidence.put("references", List.of());

        assertThat(KnowledgeEvidence.project(evidence)).isNull();

        evidence.put("retrievalOutcome", "EMPTY");
        assertThat(KnowledgeEvidence.project(evidence)).isNotNull();
        evidence.put("knowledgeVersion", null);
        assertThat(KnowledgeEvidence.project(evidence)).isNull();
        evidence.put("knowledgeVersion", "kb-v7");
        evidence.put("evidenceSource", "PRODUCT_CATALOG");
        assertThat(KnowledgeEvidence.project(evidence)).isNull();
    }

    @Test
    void explicitRetrievalErrorsStayDistinctFromEmptyEvidence() {
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("retrievalOutcome", "ERROR");
        evidence.put("businessOutcome", "ERROR");
        evidence.put("knowledgeVersion", null);
        evidence.put("evidenceSource", "UNAVAILABLE");
        evidence.put("retrievalErrorType", "TRANSPORT_ERROR");
        evidence.put("references", List.of());

        assertThat(KnowledgeEvidence.project(evidence)).containsEntry("retrievalOutcome", "ERROR")
                .containsEntry("businessOutcome", "ERROR")
                .containsEntry("evidenceSource", "UNAVAILABLE")
                .containsEntry("retrievalErrorType", "TRANSPORT_ERROR");

        evidence.put("evidenceSource", "NONE");
        assertThat(KnowledgeEvidence.project(evidence)).isNull();
        evidence.put("evidenceSource", "UNAVAILABLE");
        evidence.put("retrievalErrorType", "raw exception details");
        assertThat(KnowledgeEvidence.project(evidence)).isNull();
    }
}
