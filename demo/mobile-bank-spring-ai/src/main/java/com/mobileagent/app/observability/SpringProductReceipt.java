package com.mobileagent.app.observability;

import com.mobileagent.app.rag.RagKnowledgeResult;
import com.mobileagent.app.rag.RagOutcome;
import com.mobileagent.app.rag.adapter.ProductCatalogDocumentSource;
import com.mobileagent.app.rag.adapter.ProductCatalogRagKnowledgeService;
import io.opentelemetry.api.trace.Span;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/** Source-owned product observation. The request-local capture never enters a graph or client payload. */
public final class SpringProductReceipt {
    private final String requestAttemptId;
    private final String callId;
    private final String productCode;
    private final String documentId;
    private final String sourceVersion;
    private final Instant returnedAt;

    private SpringProductReceipt(String requestAttemptId, String callId, String productCode,
            String documentId, String sourceVersion, Instant returnedAt) {
        this.requestAttemptId = requestAttemptId;
        this.callId = callId;
        this.productCode = productCode;
        this.documentId = documentId;
        this.sourceVersion = sourceVersion;
        this.returnedAt = returnedAt;
    }

    public boolean belongsTo(String attemptId) {
        return requestAttemptId.equals(attemptId);
    }

    public Map<String, Object> businessResult() {
        return Map.of("schema_version", "1", "scope", "DEMO", "summary", "COMPLETED",
                "operations", List.of(Map.of(
                        "operation_id", operationId(),
                        "tool_call_id", toolCallId(),
                        "attempt", 1,
                        "tool_name", "shared_product_knowledge",
                        "outcome", "COMPLETED",
                        "result_code", "COMPLETED",
                        "code_source", "TOOL_STATUS",
                        "receipt_kind", "DEMO_PRODUCT_EXPLANATION_RESULT_V1",
                        "result_returned_at_utc", returnedAt.toString(),
                        "receipt", Map.of("product_code", productCode,
                                "document_id", documentId, "source_version", sourceVersion))));
    }

    private String operationId() { return "spring-product-op:" + callId; }

    private String toolCallId() { return "spring-product-call:" + callId; }

    /** Flagged, current graph node provenance only. A persisted terminal still requires forTerminal. */
    private void recordSourceSpan() {
        Span.current()
                .setAttribute("bank.product_receipt.source.operation_id", operationId())
                .setAttribute("bank.product_receipt.source.tool_call_id", toolCallId())
                .setAttribute("bank.product_receipt.source.attempt_id", requestAttemptId)
                .setAttribute("bank.product_receipt.source.product_code", productCode)
                .setAttribute("bank.product_receipt.source.document_id", documentId)
                .setAttribute("bank.product_receipt.source.source_version", sourceVersion);
    }

    public static final class Capture {
        private final String requestAttemptId;
        private int calls;
        private SpringProductReceipt receipt;

        public Capture(String requestAttemptId) {
            this.requestAttemptId = java.util.Objects.requireNonNull(requestAttemptId);
        }

        public RagKnowledgeResult observe(String exactProductCode, Supplier<RagKnowledgeResult> lookup) {
            String callId = startLookup();
            RagKnowledgeResult result = lookup.get();
            if (callId != null) {
                var observed = fromExecutedLookup(requestAttemptId, callId, exactProductCode, result, Instant.now());
                if (remember(observed)) observed.recordSourceSpan();
            }
            return result;
        }

        private synchronized String startLookup() {
            calls++;
            receipt = null;
            return calls == 1 ? UUID.randomUUID().toString() : null;
        }

        private synchronized boolean remember(SpringProductReceipt observed) {
            if (calls != 1 || observed == null) return false;
            receipt = observed;
            return true;
        }

        /** Require the same governed primary reference on the final delivered chunk. */
        public synchronized SpringProductReceipt forTerminal(String attemptId, Map<String, Object> finalEvidence) {
            var observed = receipt;
            if (observed == null || !observed.belongsTo(attemptId) || finalEvidence == null
                    || !"HIT".equals(finalEvidence.get("retrievalOutcome"))
                    || !"HIT".equals(finalEvidence.get("businessOutcome"))
                    || !"RAG_KNOWLEDGE_BASE".equals(finalEvidence.get("evidenceSource"))
                    || !(finalEvidence.get("references") instanceof List<?> references) || references.size() != 1
                    || !(references.get(0) instanceof Map<?, ?> reference)) {
                return null;
            }
            return observed.productCode.equals(reference.get("productCode"))
                    && observed.documentId.equals(reference.get("documentId"))
                    && observed.sourceVersion.equals(reference.get("sourceVersion")) ? observed : null;
        }
    }

    private static SpringProductReceipt fromExecutedLookup(String attemptId, String callId, String code,
            RagKnowledgeResult result, Instant returnedAt) {
        if (code == null || !code.matches("[A-Za-z0-9_-]{1,24}") || result == null
                || result.retrievalOutcome() != RagOutcome.HIT || result.businessOutcome() != RagOutcome.HIT
                || !ProductCatalogRagKnowledgeService.EVIDENCE_SOURCE_RAG.equals(
                        result.diagnostics().get(ProductCatalogRagKnowledgeService.DIAG_EVIDENCE_SOURCE))
                || !code.equals(result.diagnostics().get(ProductCatalogRagKnowledgeService.DIAG_TARGET_PRODUCT_CODE))
                || result.documents().isEmpty()) {
            return null;
        }
        var document = result.documents().get(0);
        if (document == null || document.getMetadata() == null
                || !code.equals(document.getMetadata().get(ProductCatalogDocumentSource.METADATA_PRODUCT_CODE))
                || !safeIdentifier(document.getId())
                || !(document.getMetadata().get(ProductCatalogDocumentSource.METADATA_SOURCE_VERSION) instanceof String version)
                || !safeIdentifier(version)) {
            return null;
        }
        return new SpringProductReceipt(attemptId, callId, code, document.getId(), version, returnedAt);
    }

    private static boolean safeIdentifier(String candidate) {
        return candidate != null && candidate.matches("[-A-Za-z0-9_:./]{1,128}")
                && !java.util.Set.of("NONE", "UNAVAILABLE", "unknown").contains(candidate);
    }
}
