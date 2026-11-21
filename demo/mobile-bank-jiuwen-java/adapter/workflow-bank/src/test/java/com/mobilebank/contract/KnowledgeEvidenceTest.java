package com.mobilebank.contract;

import java.util.List;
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
}
