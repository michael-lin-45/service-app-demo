package com.mobileagent.app.rag;

import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.rag.adapter.ProductCatalogDocumentSource;
import com.mobileagent.app.rag.adapter.ProductCatalogRagKnowledgeService;
import io.opentelemetry.api.trace.Span;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The source and first document actually used by the interpretation prompt. */
public record ProductKnowledgeEvidence(String productName, RagOutcome retrievalOutcome, RagOutcome businessOutcome,
                                       String knowledgeVersion, String evidenceSource, List<Reference> references,
                                       String evidenceText) {
    private static final Logger LOG = LoggerFactory.getLogger(ProductKnowledgeEvidence.class);

    public record Reference(String documentId, String productCode, String sourceVersion) { }

    public static ProductKnowledgeEvidence from(String productName, RagKnowledgeResult result) {
        var product = ProductCatalog.find(productName);
        var source = result.diagnostics().get(ProductCatalogRagKnowledgeService.DIAG_EVIDENCE_SOURCE);
        List<Reference> references = List.of();
        if (result.businessOutcome() == RagOutcome.HIT && !result.documents().isEmpty()) {
            var document = result.documents().get(0);
            var metadata = document.getMetadata();
            if (metadata != null && document.getId() != null
                    && metadata.get(ProductCatalogDocumentSource.METADATA_PRODUCT_CODE) instanceof String code
                    && metadata.get(ProductCatalogDocumentSource.METADATA_SOURCE_VERSION) instanceof String version) {
                references = List.of(new Reference(document.getId(), code, version));
            }
        } else if (result.businessOutcome() == RagOutcome.FALLBACK_HIT && product.isPresent()) {
            var diagnostics = result.diagnostics();
            if (diagnostics.get(ProductCatalogRagKnowledgeService.DIAG_FALLBACK_DOCUMENT_ID) instanceof String id
                    && !id.isBlank()
                    && diagnostics.get(ProductCatalogRagKnowledgeService.DIAG_FALLBACK_PRODUCT_CODE) instanceof String code
                    && code.equals(product.get().code())
                    && diagnostics.get(ProductCatalogRagKnowledgeService.DIAG_FALLBACK_SOURCE_VERSION) instanceof String version
                    && !version.isBlank()) {
                references = List.of(new Reference(id, code, version));
            }
        }
        return new ProductKnowledgeEvidence(product.map(ProductCatalog.Product::name).orElse(productName),
                result.retrievalOutcome(), result.businessOutcome(), result.knowledgeVersion(),
                source instanceof String value ? value : "NONE", references, result.evidenceText());
    }

    public void record(String caller) {
        var span = Span.current().getSpanContext();
        LOG.info("product.knowledge caller={} trace={} retrieval={} business={} version={} source={} references={}",
                caller, span.isValid() ? span.getTraceId() : "-", retrievalOutcome, businessOutcome,
                knowledgeVersion, evidenceSource, references);
    }
}
