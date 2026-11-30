package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.LoggerFactory;

/** Reports server-observed purchase stages through the bank's scoped interaction credential. */
public final class PurchaseFunnelPublisher {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(PurchaseFunnelPublisher.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(1);
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final URI endpoint;
    private final ProductInteractionIssuer issuer;

    private PurchaseFunnelPublisher(String baseUrl, ProductInteractionIssuer issuer) {
        this.endpoint = URI.create(baseUrl.replaceAll("/+$", "") + "/api/v1/ingest/purchase-flow");
        this.issuer = issuer;
    }

    public static PurchaseFunnelPublisher fromEnvironment(String baseUrl, String system, String producer) {
        ProductInteractionIssuer issuer = ProductInteractionIssuer.fromEnvironment(system, producer);
        return issuer == null || baseUrl == null || baseUrl.isBlank() ? null
                : new PurchaseFunnelPublisher(baseUrl, issuer);
    }

    public String started(String session, String turn, String product) {
        return send("started", session, turn, product, Map.of());
    }

    public void accepted(String session, String turn, String product, String flowId, String orderId) {
        if (flowId != null && orderId != null) {
            send("accepted", session, turn, product, Map.of("flowId", flowId, "orderId", orderId));
        }
    }

    private String send(String stage, String session, String turn, String product, Map<String, String> fields) {
        if (session == null || turn == null || product == null) return null;
        try {
            var payload = new LinkedHashMap<String, Object>();
            payload.put("stage", stage);
            payload.put("sessionId", session);
            payload.put("turnId", turn);
            payload.put("productCode", product);
            payload.put("issuedAt", System.currentTimeMillis());
            payload.putAll(fields);
            var request = HttpRequest.newBuilder(endpoint).timeout(TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                            Map.of("binding", issuer.signPurchase(payload)))))
                    .build();

            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                    if (response.statusCode() == 200) {
                        return JSON.readTree(response.body()).path("data").path("flowId").asText(null);
                    }
                    if (response.statusCode() < 500) {
                        LOG.debug("Purchase funnel {} rejected with HTTP {}", stage, response.statusCode());
                        return null;
                    }
                } catch (IOException unavailable) {
                    if (attempt == 1) LOG.debug("Purchase funnel {} unavailable", stage);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception invalid) {
            LOG.debug("Purchase funnel {} could not be sent", stage);
        }
        return null;
    }
}
