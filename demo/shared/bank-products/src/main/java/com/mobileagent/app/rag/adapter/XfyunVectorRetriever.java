package com.mobileagent.app.rag.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.rag.DocumentRetriever;
import com.mobileagent.app.rag.MatchType;
import com.mobileagent.app.rag.RagDocument;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Small in-process cosine index for the bank without a Spring AI vector store. */
public final class XfyunVectorRetriever implements DocumentRetriever {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ProductCatalogDocumentSource source;
    private final URI endpoint;
    private final String model;
    private final String key;
    private record Entry(RagDocument doc, double[] vector) {}
    private record Index(String version, List<Entry> entries) {}
    private volatile Index index;

    public XfyunVectorRetriever(ProductCatalogDocumentSource source, String base, String path, String model, String key) {
        this.source = source;
        endpoint = URI.create(base.replaceAll("/+$", "") + path);
        if (!"https".equals(endpoint.getScheme()) || endpoint.getHost() == null
                || !endpoint.getHost().endsWith(".xf-yun.com") || endpoint.getUserInfo() != null
                || endpoint.getQuery() != null || endpoint.getFragment() != null
                || !endpoint.getPath().endsWith("/embeddings") || model.isBlank() || key.isBlank()) {
            throw new IllegalArgumentException("Invalid models.rag-embedding configuration");
        }
        this.model = model;
        this.key = key;
    }

    public synchronized int initialize() {
        String version = source.knowledgeVersion();
        if (index != null && index.version().equals(version)) return index.entries().size();
        List<RagDocument> docs = source.loadAll();
        if (docs.isEmpty()) throw new IllegalStateException("Empty product catalog");
        var entries = new ArrayList<Entry>();
        for (int start = 0; start < docs.size(); start += 16) {
            var batch = docs.subList(start, Math.min(start + 16, docs.size()));
            var vectors = embed(batch.stream().map(RagDocument::getContent).toList());
            for (int i = 0; i < batch.size(); i++) {
                if (!entries.isEmpty() && vectors[i].length != entries.get(0).vector().length)
                    throw new IllegalStateException("Embedding dimension changed");
                entries.add(new Entry(batch.get(i), vectors[i]));
            }
        }
        if (!source.knowledgeVersion().equals(version)) throw new IllegalStateException("Product release changed");
        index = new Index(version, List.copyOf(entries));
        return entries.size();
    }

    @Override
    public List<RagDocument> retrieve(String query, int topK) {
        var current = index;
        if (current == null || !current.version().equals(source.knowledgeVersion()))
            throw new IllegalStateException("Vector index unavailable");
        double[] question = embed(List.of(query))[0];
        var results = new ArrayList<RagDocument>();
        for (var entry : current.entries()) {
            if (entry.vector().length != question.length) throw new IllegalStateException("Embedding dimension changed");
            double dot = 0;
            for (int i = 0; i < question.length; i++) dot += question[i] * entry.vector()[i];
            var doc = entry.doc();
            var metadata = new HashMap<>(doc.getMetadata());
            String name = (String)metadata.get(ProductCatalogDocumentSource.METADATA_PRODUCT_NAME);
            if (name != null && (query.equals(name) || query.startsWith(name + " ")))
                metadata.put(MatchType.METADATA_KEY, MatchType.EXACT_NAME.name());
            results.add(new RagDocument(doc.getId(), doc.getContent(), metadata, Math.min(1, Math.max(0, dot))));
        }
        results.sort(Comparator.comparingDouble(RagDocument::getScore).reversed());
        return List.copyOf(results.subList(0, topK <= 0 ? results.size() : Math.min(topK, results.size())));
    }

    private double[][] embed(List<String> inputs) {
        try {
            var body = JSON.writeValueAsBytes(Map.of("model", model, "input", inputs, "encoding_format", "float"));
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + key).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) throw new IllegalStateException("Embedding HTTP " + response.statusCode());
            return vectors(JSON.readTree(response.body()).path("data"), inputs.size());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Embedding interrupted");
        } catch (IOException ex) {
            throw new IllegalStateException("Embedding I/O failure");
        }
    }

    static double[][] vectors(JsonNode data, int count) {
        if (!data.isArray() || data.size() != count) throw new IllegalStateException("Incomplete embedding batch");
        var result = new double[count][];
        for (var row : data) {
            var id = row.path("index");
            int i = id.asInt(-1);
            var vector = row.path("embedding");
            if (!id.isIntegralNumber() || !id.canConvertToInt() || i < 0 || i >= count || result[i] != null
                    || !vector.isArray() || vector.isEmpty()) throw new IllegalStateException("Invalid embedding row");
            double[] values = new double[vector.size()];
            double sum = 0;
            for (int k = 0; k < values.length; k++) {
                var v = vector.get(k);
                if (!v.isNumber()) throw new IllegalStateException("Invalid embedding value");
                values[k] = v.doubleValue();
                sum += values[k] * values[k];
            }
            if (!(sum > 0) || !Double.isFinite(sum)) throw new IllegalStateException("Invalid embedding norm");
            double norm = Math.sqrt(sum);
            for (int k = 0; k < values.length; k++) values[k] /= norm;
            result[i] = values;
        }
        return result;
    }
}
