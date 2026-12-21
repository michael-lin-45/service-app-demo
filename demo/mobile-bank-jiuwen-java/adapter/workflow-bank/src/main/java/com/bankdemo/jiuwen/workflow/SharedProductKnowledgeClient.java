package com.bankdemo.jiuwen.workflow;

import io.opentelemetry.context.Context;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import com.fasterxml.jackson.databind.ObjectMapper;

final class SharedProductKnowledgeClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(SharedProductKnowledgeClient.class);
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final LocalProductServices local;
    private final URI endpoint;

    static SharedProductKnowledgeClient local(LocalProductServices services, io.opentelemetry.api.trace.Tracer tracer) {
        return new SharedProductKnowledgeClient(null, null, tracer, WorkflowLifecycleMeters::activeOrNoop,
                System::nanoTime, services);
    }
    private final String token;
    private final io.opentelemetry.api.trace.Tracer tracer;
    private final Supplier<WorkflowLifecycleMeters> lifecycleMeters;
    private final LongSupplier nanoTime;

    static SharedProductKnowledgeClient configured(String endpoint, String token) {
        return configured(endpoint, token, io.opentelemetry.api.OpenTelemetry.noop().getTracer("bank-shared-rag"));
    }

    static SharedProductKnowledgeClient configured(String endpoint, String token, io.opentelemetry.api.trace.Tracer tracer) {
        return configured(endpoint, token, tracer, WorkflowLifecycleMeters::activeOrNoop, System::nanoTime);
    }

    static SharedProductKnowledgeClient configured(
            String endpoint,
            String token,
            io.opentelemetry.api.trace.Tracer tracer,
            Supplier<WorkflowLifecycleMeters> lifecycleMeters,
            LongSupplier nanoTime) {
        if (endpoint.isBlank() && token.isBlank()) {
            return null;
        }
        URI uri = URI.create(endpoint);
        if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost()) || uri.getPort() < 1
                || !"/internal/bank/product-knowledge".equals(uri.getPath()) || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null || !token.matches("[A-Za-z0-9_-]{24,}")) {
            throw new IllegalArgumentException("Invalid shared product RAG binding");
        }
        return new SharedProductKnowledgeClient(uri, token, tracer, lifecycleMeters, nanoTime, null);
    }

    private SharedProductKnowledgeClient(
            URI endpoint,
            String token,
            io.opentelemetry.api.trace.Tracer tracer,
            Supplier<WorkflowLifecycleMeters> lifecycleMeters,
            LongSupplier nanoTime, LocalProductServices local) {
        this.local = local;
        this.endpoint = endpoint;
        this.token = token;
        this.tracer = java.util.Objects.requireNonNull(tracer);
        this.lifecycleMeters = java.util.Objects.requireNonNull(lifecycleMeters, "lifecycleMeters");
        this.nanoTime = java.util.Objects.requireNonNull(nanoTime, "nanoTime");
    }

    record Reference(String documentId, String productCode, String sourceVersion) { }

    record Knowledge(String productName, String retrievalOutcome, String businessOutcome, String knowledgeVersion,
                     String evidenceSource, List<Reference> references, String evidenceText,
                     String retrievalErrorType,
                     @com.fasterxml.jackson.annotation.JsonIgnore BankProductCatalog.PurchaseStatus purchaseCapability) {
        Knowledge(String productName, String retrievalOutcome, String businessOutcome, String knowledgeVersion,
                  String evidenceSource, List<Reference> references, String evidenceText, String retrievalErrorType) {
            this(productName, retrievalOutcome, businessOutcome, knowledgeVersion,
                    evidenceSource, references, evidenceText, retrievalErrorType, null);
        }
        private static final Set<String> RETRIEVAL_OUTCOMES = Set.of("HIT", "EMPTY", "ERROR");
        private static final Set<String> BUSINESS_OUTCOMES = Set.of("HIT", "FALLBACK_HIT", "EMPTY", "ERROR");
        private static final Set<String> ERROR_TYPES = Set.of(
                "RAG_RETRIEVAL_ERROR", "TRANSPORT_ERROR", "INTERRUPTED", "INVALID_RESPONSE");

        private static boolean validErrorType(String value) {
            return value != null && (ERROR_TYPES.contains(value) || value.matches("HTTP_STATUS_[1-5][0-9]{2}"));
        }

        boolean valid() {
            boolean outcomeMatchesSource = ("HIT".equals(businessOutcome)
                    && "HIT".equals(retrievalOutcome) && "RAG_KNOWLEDGE_BASE".equals(evidenceSource)
                    || "EMPTY".equals(businessOutcome)
                    && "EMPTY".equals(retrievalOutcome) && "NONE".equals(evidenceSource)
                    || "EMPTY".equals(businessOutcome)
                    && "ERROR".equals(retrievalOutcome) && "NONE".equals(evidenceSource)
                    || "FALLBACK_HIT".equals(businessOutcome)
                    && !"HIT".equals(retrievalOutcome) && "PRODUCT_CATALOG".equals(evidenceSource)
                    || "ERROR".equals(businessOutcome) && "ERROR".equals(retrievalOutcome)
                    && "UNAVAILABLE".equals(evidenceSource) && validErrorType(retrievalErrorType));
            boolean error = "ERROR".equals(businessOutcome);
            return retrievalOutcome != null && RETRIEVAL_OUTCOMES.contains(retrievalOutcome)
                    && businessOutcome != null && BUSINESS_OUTCOMES.contains(businessOutcome)
                    && outcomeMatchesSource
                    && productName != null && !productName.isBlank()
                    && (error || knowledgeVersion != null && !knowledgeVersion.isBlank())
                    && evidenceSource != null
                    && (retrievalErrorType == null || "ERROR".equals(retrievalOutcome)
                        && validErrorType(retrievalErrorType))
                    && references != null && evidenceText != null
                    && references.stream().allMatch(ref -> ref != null && ref.documentId() != null
                        && ref.productCode() != null && ref.sourceVersion() != null)
                    && (("EMPTY".equals(businessOutcome) || error) ? evidenceText.isBlank() && references.isEmpty()
                        : !evidenceText.isBlank() && !references.isEmpty());
        }

        boolean hasEvidence() {
            return !evidenceText.isBlank();
        }

        Map<String, Object> receipt(String expectedProductCode) {
            Map<String, Object> value = new java.util.LinkedHashMap<>();
            boolean retrievalError = "ERROR".equals(businessOutcome)
                    || "ERROR".equals(retrievalOutcome) && "NONE".equals(evidenceSource);
            value.put("retrievalOutcome", retrievalOutcome);
            value.put("businessOutcome", retrievalError ? "ERROR" : businessOutcome);
            value.put("knowledgeVersion", knowledgeVersion); value.put("evidenceSource", evidenceSource);
            value.put("references", references == null ? List.of() : references.stream().map(ref -> {
                Map<String, Object> row = new java.util.LinkedHashMap<>();
                row.put("documentId", ref.documentId()); row.put("productCode", ref.productCode()); row.put("sourceVersion", ref.sourceVersion()); return row;
            }).toList());
            if (retrievalError) {
                value.put("evidenceSource", "UNAVAILABLE");
                String errorType = retrievalErrorType == null ? "RAG_RETRIEVAL_ERROR" : retrievalErrorType;
                value.put("retrievalErrorType", errorType);
            }
            return com.mobilebank.contract.KnowledgeEvidence.project(value, expectedProductCode);
        }
    }

    record LookupResult(Knowledge knowledge, SharedRagStageTimings stages) { }

    private static LookupResult error(String productName, String errorType) {
        return new LookupResult(
                new Knowledge(productName, "ERROR", "ERROR", null, "UNAVAILABLE", List.of(), "", errorType, null), null);
    }

    Knowledge lookup(String productName, String question) {
        var span = local != null
                ? tracer.spanBuilder("bank.product_knowledge").setAttribute("agent.layer", "L2").startSpan()
                : tracer.spanBuilder("http.client.shared_product_knowledge")
                        .setSpanKind(io.opentelemetry.api.trace.SpanKind.CLIENT)
                        .setAttribute("agent.layer", "L2")
                        .setAttribute("server.address", endpoint.getHost()).setAttribute("server.port", endpoint.getPort()).startSpan();
        long startedNanos = nanoTime.getAsLong();
        try (var scope = span.makeCurrent()) {
            WorkflowLifecycleMeters meters = lifecycleMeters.get();
            var lookup = lookupActual(productName, question, meters);
            long elapsedNanos = Math.max(0L, nanoTime.getAsLong() - startedNanos);
            if (lookup == null) {
                span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR);
                return null;
            }
            var result = lookup.knowledge();
            int refCount = result.references() == null ? 0 : result.references().size();
            span.setAttribute("rag.retrieval.outcome", result.retrievalOutcome());
            span.setAttribute("rag.business.outcome", result.businessOutcome());
            span.setAttribute("rag.reference.count", refCount);
            if (result.knowledgeVersion() != null) span.setAttribute("rag.knowledge.version", result.knowledgeVersion());
            if ("ERROR".equals(result.retrievalOutcome())) {
                span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR);
            } else {
                span.setStatus(io.opentelemetry.api.trace.StatusCode.OK);
            }
            var stages = lookup.stages();
            if (local != null) {
                span.setAttribute("rag.source", "local");
            } else if (stages == null || (stages.retrieval() == null && stages.rerank() == null)) {
                // 无阶段头（传输失败/旧版共享 RAG）：退回组合对象，避免失败的 RAG 调用从调用明细消失。
                span.updateName("RAG:shared_product_knowledge");
                span.setAttribute("ai.span.kind", "RAG");
                span.setAttribute("rag.retriever", "shared_product_knowledge");
            } else {
                recordStageSpans(stages);
            }
            if (meters != null) {
                meters.recordRagLookup(elapsedNanos, result.retrievalOutcome(), stages);
                if (stages != null) {
                    try {
                        meters.recordRagStages(stages);
                    } catch (RuntimeException error) {
                        LOG.warn("Failed to record shared RAG stages: errorType={}",
                                error.getClass().getSimpleName());
                    }
                }
            }
            return result;
        } finally { span.end(); }
    }

    /**
     * 把共享 RAG 阶段头里的真实阶段耗时落成与 Spring AI 同名的子 span。
     * 时长取服务端实测值；绝对位置按「rerank 收尾贴近响应到达时刻」顺序回推，
     * 不伪造未观测到的时长，只用于让调用明细与链路视图呈现同一组 RAG 阶段对象。
     */
    private void recordStageSpans(SharedRagStageTimings stages) {
        var retrieval = stages.retrieval();
        var rerank = stages.rerank();
        Instant now = Instant.now();
        long cursor = now.getEpochSecond() * 1_000_000_000L + now.getNano();
        if (rerank != null) {
            long duration = Math.max(0L, rerank.nanos());
            long start = cursor - duration;
            var span = tracer.spanBuilder("RAG:rerank")
                    .setSpanKind(io.opentelemetry.api.trace.SpanKind.INTERNAL)
                    .setStartTimestamp(start, TimeUnit.NANOSECONDS)
                    .setAttribute("agent.layer", "L2")
                    .setAttribute("rag.reranker", rerank.model())
                    .setAttribute("rag.top_k", Integer.toString(rerank.topK()))
                    .setAttribute("rag.candidate_count", Integer.toString(rerank.candidateCount()))
                    .startSpan();
            span.setStatus(io.opentelemetry.api.trace.StatusCode.OK);
            span.end(cursor, TimeUnit.NANOSECONDS);
            cursor = start;
        }
        if (retrieval != null) {
            long duration = Math.max(0L, retrieval.nanos());
            long start = cursor - duration;
            var span = tracer.spanBuilder("RAG:retrieve")
                    .setSpanKind(io.opentelemetry.api.trace.SpanKind.INTERNAL)
                    .setStartTimestamp(start, TimeUnit.NANOSECONDS)
                    .setAttribute("agent.layer", "L2")
                    .setAttribute("rag.retriever", retrieval.store())
                    .setAttribute("rag.collection", retrieval.index())
                    .setAttribute("rag.index", retrieval.index())
                    .setAttribute("rag.top_k", Integer.toString(retrieval.topK()))
                    .startSpan();
            span.setStatus(io.opentelemetry.api.trace.StatusCode.OK);
            span.end(cursor, TimeUnit.NANOSECONDS);
        }
    }

    private LookupResult lookupActual(String productName, String question, WorkflowLifecycleMeters meters) {
        String requestedName = productName == null ? "" : productName.strip();
        String requestedQuestion = question == null ? "" : question;
        if (requestedName.isBlank() || requestedName.length() > 200 || requestedQuestion.length() > 4096) {
            return null;
        }
        var expectedProduct = BankProductCatalog.find(requestedName);
        String lookupName = expectedProduct.map(product -> product.name()).orElse(requestedName);
        String expectedProductCode = expectedProduct.map(product -> product.code()).orElse(null);
        if (local != null) {
            try {
                return local.lookup(lookupName, requestedQuestion, tracer);
            } catch (RuntimeException failure) {
                LOG.warn("Local product lookup failed: {}", failure.getClass().getSimpleName());
                return error(lookupName, "RAG_RETRIEVAL_ERROR");
            }
        }
        final String requestBody;
        try {
            requestBody = JSON.writeValueAsString(Map.of("productName", lookupName, "question", requestedQuestion));
        } catch (IOException | RuntimeException invalidRequest) {
            return error(lookupName, "INVALID_RESPONSE");
        }
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody));
        boolean transferStages = meters != null && meters.isRecordingActive();
        if (transferStages) {
            request.header(SharedRagStageTimings.VERSION_HEADER, SharedRagStageTimings.VERSION);
        }
        final HttpResponse<String> response;
        // The other demo is a separate observation owner. Keep the Jiuwen client
        // span and stage handoff, but do not propagate its parent to that bank.
        try (var boundary = Context.root().makeCurrent()) {
            response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return error(lookupName, "INTERRUPTED");
        } catch (IOException | RuntimeException unavailable) {
            return error(lookupName, "TRANSPORT_ERROR");
        }
        if (response.statusCode() != 200) {
            return error(lookupName, "HTTP_STATUS_" + response.statusCode());
        }
        try {
            var knowledge = JSON.readValue(response.body(), Knowledge.class);
            if (knowledge != null && knowledge.valid() && lookupName.equals(knowledge.productName())
                    && knowledge.receipt(expectedProductCode) != null) {
                var stages = transferStages ? SharedRagStageTimings.from(response.headers()) : null;
                var capability = purchaseCapability(response, knowledge, expectedProductCode);
                return new LookupResult(new Knowledge(knowledge.productName(), knowledge.retrievalOutcome(),
                        knowledge.businessOutcome(), knowledge.knowledgeVersion(), knowledge.evidenceSource(),
                        knowledge.references(), knowledge.evidenceText(), knowledge.retrievalErrorType(), capability), stages);
            }
        } catch (IOException | RuntimeException invalidResponse) {
            // Invalid shared responses stay diagnosable failures; they never become no-hit evidence.
        }
        return error(lookupName, "INVALID_RESPONSE");
    }

    private static BankProductCatalog.PurchaseStatus purchaseCapability(HttpResponse<?> response, Knowledge knowledge,
                                                                        String expectedCode) {
        var codeHeaders = response.headers().allValues("X-Bank-Product-Code");
        var capabilityHeaders = response.headers().allValues("X-Bank-Purchase-Capability");
        if (expectedCode == null || !knowledge.hasEvidence() || knowledge.references().size() != 1
                || !expectedCode.equals(knowledge.references().get(0).productCode())
                || !List.of(expectedCode).equals(codeHeaders) || capabilityHeaders.size() != 1) {
            return null;
        }
        return ProductInterpretationPresentation.purchaseCapability(capabilityHeaders.get(0));
    }
}
