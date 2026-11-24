package com.mobileagent.app.rag;

import com.mobileagent.app.rag.adapter.ProductCatalogDocumentSource;
import com.mobileagent.app.rag.adapter.ProductCatalogRagKnowledgeService;
import io.opentelemetry.api.trace.Span;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The source and first document actually used by the interpretation prompt. */
public record ProductKnowledgeEvidence(String productName, RagOutcome retrievalOutcome, RagOutcome businessOutcome,
                                       String knowledgeVersion, String evidenceSource, List<Reference> references,
                                       String evidenceText) {
    private static final Logger LOG = LoggerFactory.getLogger(ProductKnowledgeEvidence.class);

    public record Reference(String documentId, String productCode, String sourceVersion) { }

    public static ProductKnowledgeEvidence from(String productName, RagKnowledgeResult result) {
        Map<String, Object> diagnostics = result.diagnostics();
        String resolvedName = text(diagnostics, ProductCatalogRagKnowledgeService.DIAG_TARGET_PRODUCT_NAME);
        if (resolvedName == null) resolvedName = productName;
        String targetCode = text(diagnostics, ProductCatalogRagKnowledgeService.DIAG_TARGET_PRODUCT_CODE);
        var source = diagnostics.get(ProductCatalogRagKnowledgeService.DIAG_EVIDENCE_SOURCE);
        List<Reference> references = List.of();
        if (result.businessOutcome() == RagOutcome.HIT && !result.documents().isEmpty()) {
            var document = result.documents().get(0);
            var metadata = document.getMetadata();
            if (metadata != null && document.getId() != null
                    && metadata.get(ProductCatalogDocumentSource.METADATA_PRODUCT_CODE) instanceof String code
                    && metadata.get(ProductCatalogDocumentSource.METADATA_SOURCE_VERSION) instanceof String version) {
                if (targetCode == null || targetCode.equals(code)) {
                    references = List.of(new Reference(document.getId(), code, version));
                }
            }
            if (targetCode != null && metadata != null
                    && metadata.get(ProductCatalogDocumentSource.METADATA_PRODUCT_NAME) instanceof String name) {
                resolvedName = name;
            }
        } else if (result.businessOutcome() == RagOutcome.FALLBACK_HIT) {
            String id = text(diagnostics, ProductCatalogRagKnowledgeService.DIAG_FALLBACK_DOCUMENT_ID);
            String code = text(diagnostics, ProductCatalogRagKnowledgeService.DIAG_FALLBACK_PRODUCT_CODE);
            String version = text(diagnostics, ProductCatalogRagKnowledgeService.DIAG_FALLBACK_SOURCE_VERSION);
            if (id != null && !id.isBlank() && code != null && !code.isBlank()
                    && version != null && !version.isBlank()
                    && targetCode != null && targetCode.equals(code)) {
                references = List.of(new Reference(id, code, version));
            }
            String fallbackName = text(diagnostics, ProductCatalogRagKnowledgeService.DIAG_FALLBACK_PRODUCT_NAME);
            if (fallbackName != null) resolvedName = fallbackName;
        }
        return new ProductKnowledgeEvidence(resolvedName,
                result.retrievalOutcome(), result.businessOutcome(), result.knowledgeVersion(),
                source instanceof String value ? value : "NONE", references, result.evidenceText());
    }

    private static String text(Map<String, Object> values, String key) {
        Object value = values.get(key);
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    public void record(String caller) {
        var span = Span.current().getSpanContext();
        LOG.info("product.knowledge caller={} trace={} retrieval={} business={} version={} source={} references={}",
                caller, span.isValid() ? span.getTraceId() : "-", retrievalOutcome, businessOutcome,
                knowledgeVersion, evidenceSource, references);
    }
}
