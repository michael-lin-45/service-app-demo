package com.bankdemo.jiuwen.workflow;

import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.mock.ProductSelection;
import com.mobileagent.app.rag.ProductKnowledgeEvidence;
import com.mobileagent.app.rag.RagPipeline;
import com.mobileagent.app.rag.adapter.ProductCatalogDocumentSource;
import com.mobileagent.app.rag.adapter.ProductCatalogRagKnowledgeService;
import com.mobileagent.app.rag.adapter.SharedProductCatalogReader;
import com.mobileagent.app.rag.adapter.XfyunReRanker;
import com.mobileagent.app.rag.adapter.XfyunVectorRetriever;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Owns only this runtime's index. The catalog and selection rules are compiled into both banks. */
@Component
@ConditionalOnProperty(name = "workflow.bank.products.local", havingValue = "true")
final class LocalProductServices {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(LocalProductServices.class);
    private final SharedProductCatalogReader catalog;
    private final ProductCatalogDocumentSource docs;
    private final XfyunVectorRetriever vectors;
    private final XfyunReRanker ranker;
    private final int candidates;
    private final int topK;
    private final double minScore;
    private final String index;
    static final String RECOMMENDATION_SOURCE = "ProductSelection+SharedProductCatalogReader";
    private final AtomicBoolean indexing = new AtomicBoolean();

    LocalProductServices(Environment config) {
        catalog = new SharedProductCatalogReader(Path.of(config.getProperty(
                SharedProductCatalogReader.DATABASE_PROPERTY, config.getRequiredProperty("workflow.bank.account.db"))));
        docs = new ProductCatalogDocumentSource(catalog);
        String key = config.getProperty("models.rag-embedding.api-key", config.getProperty("RAG_EMBEDDING_API_KEY", ""));
        vectors = new XfyunVectorRetriever(docs,
                config.getProperty("models.rag-embedding.base-url", config.getProperty("RAG_EMBEDDING_BASE_URL", "https://maas-api.cn-huabei-1.xf-yun.com")),
                config.getProperty("models.rag-embedding.embeddings-path", config.getProperty("RAG_EMBEDDING_PATH", "/v2/embeddings")),
                config.getProperty("models.rag-embedding.model", config.getProperty("RAG_EMBEDDING_MODEL", "xop3qwen8bembedding")), key);
        ranker = new XfyunReRanker(config.getProperty("models.rag-rerank.url",
                config.getProperty("RAG_RERANK_URL", "https://maas-api.cn-huabei-1.xf-yun.com/v2/rerank")),
                config.getProperty("models.rag-rerank.model", config.getProperty("RAG_RERANK_MODEL", "xop3qwen8breranker")),
                config.getProperty("models.rag-rerank.api-key", config.getProperty("RAG_RERANK_API_KEY", key)));
        candidates = config.getProperty("rag.candidate-k", Integer.class, 8);
        topK = config.getProperty("rag.top-k", Integer.class, 3);
        minScore = config.getProperty("rag.min-score", Double.class, 0.62);
        index = config.getProperty("rag.index-name", "demo-product-catalog-v1");
        if (topK < 1 || topK > candidates || !index.matches("[A-Za-z0-9._-]{1,64}"))
            throw new IllegalArgumentException("Invalid product retrieval settings");
        catalog.snapshot();
    }

    @jakarta.annotation.PostConstruct
    void warmup() {
        if (!indexing.compareAndSet(false, true)) return;
        Thread thread = new Thread(() -> {
            try {
                LOG.info("Jiuwen product index ready: documents={}", vectors.initialize());
            } catch (RuntimeException failure) {
                LOG.warn("Product index unavailable, using catalog evidence: {}", failure.getClass().getSimpleName());
            } finally {
                indexing.set(false);
            }
        }, "jiuwen-product-index");
        thread.setDaemon(true);
        thread.start();
    }

    Map<String, Object> recommend(Map<String, Object> request) {
        var selection = ProductSelection.select((String)request.get("risk"), (String)request.get("productType"),
                (String)request.get("focusArea"), true);
        var snapshot = catalog.snapshot();
        var rows = new ArrayList<Map<String, Object>>();
        for (String code : selection.codes()) {
            var p = snapshot.products().stream().filter(item -> code.equals(item.code())).findFirst().orElseThrow();
            var row = new LinkedHashMap<String, Object>();
            row.put("code", p.code()); row.put("name", p.name());
            row.put("riskLevel", p.riskLevel()); row.put("riskLabel", p.riskLabel());
            row.put("yieldText", p.yieldText()); row.put("term", p.term());
            row.put("minInvest", p.minInvest()); row.put("fee", p.fee()); row.put("assets", p.assets());
            var capability = ProductCatalog.capabilityOf(p);
            row.put("purchaseCapability", capability.code());
            row.put("buyEnabled", capability == ProductCatalog.PurchaseCapability.PURCHASABLE);
            rows.add(row);
        }
        return Map.of("status", rows.isEmpty() ? "EMPTY" : "COMPLETED", "source", RECOMMENDATION_SOURCE,
                "catalogVersion", snapshot.version(), "recommendations", rows);
    }

    SharedProductKnowledgeClient.LookupResult lookup(String name, String question, Tracer tracer) {
        var timings = new Timings();
        var pipeline = new RagPipeline((query, k) -> {
            var span = tracer.spanBuilder("RAG:retrieve").setAttribute("agent.layer", "L2")
                    .setAttribute("rag.retriever", "simple").setAttribute("rag.index", index)
                    .setAttribute("rag.collection", index).setAttribute("rag.top_k", Integer.toString(k)).startSpan();
            long start = System.nanoTime();
            try (var scope = span.makeCurrent()) {
                var result = vectors.retrieve(query, k);
                timings.retrieve = new SharedRagStageTimings.Retrieval(System.nanoTime() - start, "simple", index, k);
                span.setStatus(StatusCode.OK);
                return result;
            } catch (RuntimeException failure) {
                span.setStatus(StatusCode.ERROR);
                warmup();
                throw failure;
            } finally { span.end(); }
        }, (query, docsToRank, k) -> {
            var span = tracer.spanBuilder("RAG:rerank").setAttribute("agent.layer", "L2")
                    .setAttribute("rag.reranker", ranker.model()).setAttribute("rag.top_k", Integer.toString(k))
                    .setAttribute("rag.candidate_count", Integer.toString(docsToRank.size())).startSpan();
            long start = System.nanoTime();
            try (var scope = span.makeCurrent()) {
                var result = ranker.rerank(query, docsToRank, k);
                timings.rerank = new SharedRagStageTimings.Rerank(System.nanoTime() - start, ranker.model(), k, docsToRank.size());
                span.setStatus(StatusCode.OK);
                return result;
            } catch (RuntimeException failure) {
                span.setStatus(StatusCode.ERROR);
                throw failure;
            } finally { span.end(); }
        }, minScore, docs.knowledgeVersion(), null);
        var service = new ProductCatalogRagKnowledgeService(pipeline, docs, candidates, topK);
        var evidence = ProductKnowledgeEvidence.from(name, service.retrieve(name, question));
        evidence.record("jiuwen");
        var references = evidence.references().stream().map(ref -> new SharedProductKnowledgeClient.Reference(
                ref.documentId(), ref.productCode(), ref.sourceVersion())).toList();
        var capability = docs.findProduct(name).filter(p -> references.size() == 1
                && p.code().equals(references.get(0).productCode()))
                .map(p -> ProductInterpretationPresentation.purchaseCapability(ProductCatalog.capabilityOf(p).code()))
                .orElse(null);
        var knowledge = new SharedProductKnowledgeClient.Knowledge(evidence.productName(), evidence.retrievalOutcome().name(),
                evidence.businessOutcome().name(), evidence.knowledgeVersion(), evidence.evidenceSource(), references,
                evidence.evidenceText(), null, capability);
        if (!knowledge.valid() || !name.equals(knowledge.productName()))
            throw new IllegalStateException("Invalid local product evidence");
        return new SharedProductKnowledgeClient.LookupResult(knowledge, new SharedRagStageTimings(timings.retrieve, timings.rerank));
    }

    private static final class Timings {
        SharedRagStageTimings.Retrieval retrieve;
        SharedRagStageTimings.Rerank rerank;
    }
}
