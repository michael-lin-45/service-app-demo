package com.mobileagent.app.rag.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.rag.RagDocument;
import com.mobileagent.app.rag.ReRanker;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** XFYun returns indexed scores, possibly out of order. Preserve the original
 * vector scores for the retrieval threshold and the original citation metadata. */
public final class XfyunReRanker implements ReRanker {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final URI endpoint;
    private final String apiKey;
    private final String model;

    public XfyunReRanker(String url, String model, String apiKey) {
        this.endpoint = URI.create(url);
        if (!"https".equals(endpoint.getScheme()) || endpoint.getHost() == null
                || !endpoint.getHost().endsWith(".xf-yun.com") || endpoint.getUserInfo() != null
                || endpoint.getQuery() != null || endpoint.getFragment() != null
                || !endpoint.getPath().endsWith("/rerank")
                || !model.matches("[A-Za-z0-9._-]{1,64}") || apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("Invalid models.rag-rerank configuration");
        }
        this.model = model;
        this.apiKey = apiKey;
    }

    public String model() { return model; }

    @Override
    public List<RagDocument> rerank(String query, List<RagDocument> candidates, int topK) {
        if (candidates == null || candidates.isEmpty()) return List.of();
        try {
            byte[] body = JSON.writeValueAsBytes(Map.of("model", model, "query", query,
                    "documents", candidates.stream().map(RagDocument::getContent).toList()));
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("XFYun rerank HTTP " + response.statusCode());
            }
            return ranked(JSON.readTree(response.body()), candidates, topK);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("XFYun rerank interrupted");
        } catch (IOException failure) {
            // Never include the body, request headers or query in diagnostic exceptions.
            throw new IllegalStateException("XFYun rerank I/O failure");
        }
    }

    List<RagDocument> ranked(JsonNode response, List<RagDocument> candidates, int topK) {
        JsonNode results = response.path("results");
        if (!model.equals(response.path("model").asText()) || !results.isArray()
                || results.size() != candidates.size()) {
            throw new IllegalStateException("Invalid XFYun rerank response");
        }
        record Hit(int index, double score) {}
        var hits = new ArrayList<Hit>();
        boolean[] seen = new boolean[candidates.size()];
        for (JsonNode row : results) {
            var id = row.path("index");
            int index = id.asInt(-1);
            var score = row.path("relevance_score");
            if (!id.isIntegralNumber() || !id.canConvertToInt() || index < 0 || index >= seen.length
                    || seen[index] || !score.isNumber() || !Double.isFinite(score.asDouble())
                    || score.asDouble() < 0 || score.asDouble() > 1) {
                throw new IllegalStateException("Invalid XFYun rerank result");
            }
            seen[index] = true;
            hits.add(new Hit(index, score.asDouble()));
        }
        hits.sort(Comparator.comparingDouble(Hit::score).reversed().thenComparingInt(Hit::index));
        return hits.stream().limit(topK > 0 ? topK : hits.size()).map(h -> candidates.get(h.index())).toList();
    }
}
