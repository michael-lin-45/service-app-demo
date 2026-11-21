package com.bankdemo.jiuwen.workflow;

import io.opentelemetry.context.Context;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import com.fasterxml.jackson.databind.ObjectMapper;

final class SharedProductKnowledgeClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final URI endpoint;
    private final String token;

    static SharedProductKnowledgeClient configured(String endpoint, String token) {
        if (endpoint.isBlank() && token.isBlank()) {
            return null;
        }
        URI uri = URI.create(endpoint);
        if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost()) || uri.getPort() < 1
                || !"/internal/bank/product-knowledge".equals(uri.getPath()) || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null || !token.matches("[A-Za-z0-9_-]{24,}")) {
            throw new IllegalArgumentException("Invalid shared product RAG binding");
        }
        return new SharedProductKnowledgeClient(uri, token);
    }

    private SharedProductKnowledgeClient(URI endpoint, String token) {
        this.endpoint = endpoint;
        this.token = token;
    }

    record Reference(String documentId, String productCode, String sourceVersion) { }

    record Knowledge(String productName, String retrievalOutcome, String businessOutcome, String knowledgeVersion,
                     String evidenceSource, List<Reference> references, String evidenceText) {
        private static final Set<String> RETRIEVAL_OUTCOMES = Set.of("HIT", "EMPTY", "ERROR");
        private static final Set<String> BUSINESS_OUTCOMES = Set.of("HIT", "FALLBACK_HIT", "EMPTY");

        boolean valid() {
            return retrievalOutcome != null && RETRIEVAL_OUTCOMES.contains(retrievalOutcome)
                    && businessOutcome != null && BUSINESS_OUTCOMES.contains(businessOutcome)
                    && productName != null && !productName.isBlank()
                    && knowledgeVersion != null && !knowledgeVersion.isBlank() && evidenceSource != null
                    && references != null && evidenceText != null
                    && references.stream().allMatch(ref -> ref != null && ref.documentId() != null
                        && ref.productCode() != null && ref.sourceVersion() != null)
                    && ("EMPTY".equals(businessOutcome) ? evidenceText.isBlank() && references.isEmpty()
                        : !evidenceText.isBlank() && !references.isEmpty());
        }

        boolean hasEvidence() {
            return !evidenceText.isBlank();
        }

        Map<String, Object> receipt(String expectedProductCode) {
            Map<String, Object> value = new java.util.LinkedHashMap<>();
            value.put("retrievalOutcome", retrievalOutcome); value.put("businessOutcome", businessOutcome);
            value.put("knowledgeVersion", knowledgeVersion); value.put("evidenceSource", evidenceSource);
            value.put("references", references == null ? List.of() : references.stream().map(ref -> {
                Map<String, Object> row = new java.util.LinkedHashMap<>();
                row.put("documentId", ref.documentId()); row.put("productCode", ref.productCode()); row.put("sourceVersion", ref.sourceVersion()); return row;
            }).toList());
            return com.mobilebank.contract.KnowledgeEvidence.project(value, expectedProductCode);
        }
    }

    Knowledge lookup(String productName, String question) {
        var expectedProduct = BankProductCatalog.find(productName);
        if (expectedProduct.isEmpty()) {
            return null;
        }
        var product = expectedProduct.get();
        try {
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                            Map.of("productName", product.name(), "question", question))));
            W3CTraceContextPropagator.getInstance().inject(Context.current(), request, HttpRequest.Builder::header);
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                var knowledge = JSON.readValue(response.body(), Knowledge.class);
                if (knowledge != null && knowledge.valid() && product.name().equals(knowledge.productName())
                        && knowledge.receipt(product.code()) != null) {
                    return knowledge;
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException unavailable) {
            // The caller records a shared-source failure and never fabricates a directory result.
        }
        return null;
    }
}
