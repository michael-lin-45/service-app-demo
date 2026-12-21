/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Local catalog for independent installations. Explicit HTTP bindings remain available for older deployments. */
final class SharedProductRecommendationClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> PRODUCT_FIELDS = Set.of(
            "code", "name", "riskLevel", "riskLabel", "yieldText", "term", "minInvest", "fee", "assets");
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final LocalProductServices local;
    private final URI endpoint;

    static SharedProductRecommendationClient local(LocalProductServices products) {
        return new SharedProductRecommendationClient(null, null, products);
    }
    private final String token;

    static SharedProductRecommendationClient fromKnowledgeBinding(String knowledgeEndpoint, String token) {
        if ((knowledgeEndpoint == null || knowledgeEndpoint.isBlank()) && (token == null || token.isBlank())) {
            return null;
        }
        URI uri = URI.create(knowledgeEndpoint == null ? "" : knowledgeEndpoint);
        if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost()) || uri.getPort() < 1
                || !"/internal/bank/product-knowledge".equals(uri.getPath()) || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null || token == null
                || !token.matches("[A-Za-z0-9_-]{24,}")) {
            throw new IllegalArgumentException("Invalid shared product recommendation binding");
        }
        URI recommendationEndpoint = URI.create("http://127.0.0.1:" + uri.getPort()
                + "/internal/bank/wealth-recommendations");
        return new SharedProductRecommendationClient(recommendationEndpoint, token, null);
    }

    private SharedProductRecommendationClient(URI endpoint, String token, LocalProductServices local) {
        this.local = local;
        this.endpoint = endpoint;
        this.token = token;
    }

    Map<String, Object> recommend(Map<String, Object> inputs) {
        Map<String, Object> body = requestBody(inputs);
        if (body == null) {
            return unavailable("INVALID_REQUEST");
        }
        try {
            if (local != null) return parseRows(local.recommend(body));
            HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response;
            try (var boundary = io.opentelemetry.context.Context.root().makeCurrent()) {
                response = client.send(request, HttpResponse.BodyHandlers.ofString());
            }
            if (response.statusCode() != 200) {
                return unavailable("HTTP_STATUS_" + response.statusCode());
            }
            return parseResponse(response.body());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return unavailable("INTERRUPTED");
        } catch (IOException | RuntimeException failure) {
            return unavailable("TRANSPORT_ERROR");
        }
    }

    private static Map<String, Object> requestBody(Map<String, Object> inputs) {
        if (inputs == null || !(inputs.get("query") instanceof String query)
                || query.isBlank() || query.length() > 4096) {
            return null;
        }
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("query", query);
        for (String field : List.of("risk", "productType", "focusArea")) {
            Object value = inputs.get(field);
            if (value == null) {
                continue;
            }
            if (!(value instanceof String text) || text.length() > 200) {
                return null;
            }
            if (!text.isBlank()) {
                request.put(field, text);
            }
        }
        return request;
    }

    private static Map<String, Object> parseResponse(String responseBody) {
        try {
            Map<String, Object> response = JSON.readValue(responseBody, new TypeReference<>() { });
            return parseRows(response);
        } catch (IOException | RuntimeException invalid) {
            return unavailable("INVALID_RESPONSE");
        }
    }

    private static Map<String, Object> parseRows(Map<String, Object> response) {
        String status = text(response.get("status"));
        String source = text(response.get("source"));
        String catalogVersion = text(response.get("catalogVersion"));
        Object recommendationValue = response.get("recommendations");
        if (!Set.of("COMPLETED", "EMPTY").contains(status) || source == null || catalogVersion == null
                || !(recommendationValue instanceof List<?> rows)) {
            return unavailable("INVALID_RESPONSE");
        }
        List<Map<String, Object>> recommendations = new ArrayList<>();
        for (Object row : rows) {
            Map<String, Object> product = productRow(row);
            if (product == null) {
                return unavailable("INVALID_RESPONSE");
            }
            recommendations.add(product);
        }
        if ("EMPTY".equals(status) != recommendations.isEmpty()) {
            return unavailable("INVALID_RESPONSE");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", status);
        data.put("source", source);
        data.put("catalogVersion", catalogVersion);
        data.put("recommendations", List.copyOf(recommendations));
        String message = text(response.get("message"));
        if (message != null) {
            data.put("message", message);
        }
        return envelope(data);
    }

    private static Map<String, Object> productRow(Object value) {
        if (!(value instanceof Map<?, ?> raw)) {
            return null;
        }
        Map<String, Object> row = new LinkedHashMap<>();
        for (String field : PRODUCT_FIELDS) {
            Object fieldValue = raw.get(field);
            if (fieldValue == null) {
                continue;
            }
            if (!(fieldValue instanceof String text) || text.isBlank() || text.length() > 4096) {
                return null;
            }
            row.put(field, text);
        }
        if (!row.containsKey("code") || !row.containsKey("name")) {
            return null;
        }
        // Old sources omit these fields. Incomplete or invalid capability is never
        // promoted to a purchase decision; retain the original text-only row.
        if (raw.get("purchaseCapability") instanceof String capability
                && Set.of("PURCHASABLE", "DISPLAY_ONLY", "OFF_SALE", "NEED_CHOICE", "NOT_SUPPORTED_ONLINE").contains(capability)
                && raw.get("buyEnabled") instanceof Boolean enabled
                && (!enabled || "PURCHASABLE".equals(capability))) {
            row.put("purchaseCapability", capability);
            row.put("buyEnabled", enabled);
        }
        // Keep Spring fields intact and add aliases consumed by the existing Jiuwen card pipeline.
        row.put("product", row.get("name"));
        if (row.containsKey("riskLevel")) {
            row.put("risk", row.get("riskLevel"));
        }
        if (row.containsKey("yieldText")) {
            row.put("annualRate", row.get("yieldText"));
        }
        return Map.copyOf(row);
    }

    static Map<String, Object> unavailable(String errorCode) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", "UNAVAILABLE");
        data.put("recommendations", List.of());
        data.put("errorCode", errorCode);
        return envelope(data);
    }

    private static Map<String, Object> envelope(Map<String, Object> data) {
        return Map.of("errCode", 0, "data", Map.copyOf(data));
    }

    private static String text(Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }
}
