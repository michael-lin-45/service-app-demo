package com.mobileagent.app.rag;

import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.observability.rag.RagStageTimingHandoff;
import com.mobileagent.app.rag.adapter.SharedProductCatalogReader;
import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Exposes the same in-process product knowledge service to the local Workflow bank. */
@RestController
@ConditionalOnProperty(name = "bank.shared-rag.enabled", havingValue = "true")
public class SharedProductKnowledgeController {
    private static final String RECOMMENDATION_SOURCE = "MockBankingService.wealthFilter+SharedProductCatalogReader";
    private final RagKnowledgeService knowledge;
    private final MockBankingService banking;
    private final SharedProductCatalogReader productCatalog;
    private final byte[] authorization;

    public SharedProductKnowledgeController(RagKnowledgeService knowledge, MockBankingService banking,
            SharedProductCatalogReader productCatalog,
            @Value("${bank.shared-rag.token:${BANK_SHARED_RAG_TOKEN:}}") String token) {
        if (!token.matches("[A-Za-z0-9_-]{24,}")) {
            throw new IllegalArgumentException("Shared product RAG requires a dedicated token");
        }
        this.knowledge = knowledge;
        this.banking = banking;
        this.productCatalog = productCatalog;
        this.authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
    }

    record Lookup(String productName, String question) { }
    record RecommendationLookup(String query, String risk, String productType, String focusArea) { }
    record ProductRecommendation(String code, String name, String riskLevel, String riskLabel,
            String yieldText, String term, String minInvest, String fee, String assets,
            String purchaseCapability, boolean buyEnabled) { }
    record RecommendationResponse(String status, String source, String catalogVersion,
            List<ProductRecommendation> recommendations) { }

    @PostMapping("/internal/bank/product-knowledge")
    ResponseEntity<ProductKnowledgeEvidence> lookup(@RequestBody Lookup input, HttpServletRequest request) {
        if (!authorized(request)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (input.productName() == null || input.productName().isBlank() || input.productName().length() > 200
                || input.question() == null || input.question().length() > 4096) {
            return ResponseEntity.badRequest().build();
        }
        if (RagStageTimingHandoff.VERSION.equals(request.getHeader(RagStageTimingHandoff.VERSION_HEADER))) {
            var handoff = new RagStageTimingHandoff();
            try (var scope = handoff.bind()) {
                var evidence = lookupProduct(input);
                return ResponseEntity.ok().headers(handoff.responseHeaders())
                        .headers(productPurchaseHeaders(evidence)).body(evidence);
            }
        }
        var evidence = lookupProduct(input);
        return ResponseEntity.ok().headers(productPurchaseHeaders(evidence)).body(evidence);
    }

    private ProductKnowledgeEvidence lookupProduct(Lookup input) {
        var evidence = ProductKnowledgeEvidence.from(input.productName(),
                knowledge.retrieve(input.productName(), input.question()));
        evidence.record("workflow");
        return evidence;
    }

    private HttpHeaders productPurchaseHeaders(ProductKnowledgeEvidence evidence) {
        var headers = new HttpHeaders();
        if (evidence.references().size() != 1) {
            return headers;
        }
        var reference = evidence.references().get(0);
        String code = reference.productCode();
        if (!code.matches("[A-Za-z0-9_-]{1,64}")) {
            return headers;
        }
        try {
            var snapshot = productCatalog.snapshot();
            if (!snapshot.version().equals(reference.sourceVersion())) {
                return headers;
            }
            snapshot.products().stream()
                    .filter(product -> code.equals(product.code()) && product.name().equals(evidence.productName()))
                    .findFirst()
                    .map(ProductCatalog::capabilityOf)
                    .ifPresent(capability -> {
                        headers.set("X-Bank-Product-Code", code);
                        headers.set("X-Bank-Purchase-Capability", capability.code());
                    });
        } catch (IllegalStateException unavailable) {
            // The knowledge response can still carry the cited facts while purchase capability is unavailable.
        }
        return headers;
    }

    @PostMapping("/internal/bank/wealth-recommendations")
    ResponseEntity<RecommendationResponse> recommend(
            @RequestBody RecommendationLookup input, HttpServletRequest request) {
        if (!authorized(request)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (input == null || input.query() == null || input.query().isBlank() || input.query().length() > 512
                || exceeds(input.risk(), 64) || exceeds(input.productType(), 64) || exceeds(input.focusArea(), 64)) {
            return ResponseEntity.badRequest().build();
        }

        String catalogVersion = "";
        try {
            var snapshot = productCatalog.snapshot();
            catalogVersion = snapshot.version();
            var result = banking.wealthFilter(blankToNull(input.risk()),
                    blankToNull(input.productType()), blankToNull(input.focusArea()), "zh-CN");
            List<String> selectedCodes = result.selectedCodes();
            boolean catalogSelection = selectedCodes != null && !selectedCodes.isEmpty();
            if (selectedCodes == null && !result.cards().isEmpty()
                    && result.cards().get(0).get("products") instanceof List<?> products) {
                selectedCodes = products.stream().filter(java.util.Map.class::isInstance)
                        .map(java.util.Map.class::cast).map(row -> row.get("code"))
                        .filter(String.class::isInstance).map(String.class::cast).toList();
            }
            if (selectedCodes == null) return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(unavailableResponse(catalogVersion));
            List<ProductRecommendation> recommendations = projectRecommendations(selectedCodes, snapshot, catalogSelection);
            if (!selectedCodes.isEmpty() && recommendations.size() != selectedCodes.size()) {
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body(unavailableResponse(catalogVersion));
            }
            String status = selectedCodes.isEmpty() ? "EMPTY" : "COMPLETED";
            return ResponseEntity.ok(new RecommendationResponse(status, RECOMMENDATION_SOURCE,
                    catalogVersion, recommendations));
        } catch (RuntimeException unavailable) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(unavailableResponse(catalogVersion));
        }
    }

    private boolean authorized(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        return loopback(request.getRemoteAddr()) && header != null
                && MessageDigest.isEqual(authorization, header.getBytes(StandardCharsets.UTF_8));
    }

    private static RecommendationResponse unavailableResponse(String catalogVersion) {
        return new RecommendationResponse("UNAVAILABLE", RECOMMENDATION_SOURCE, catalogVersion, List.of());
    }

    private static List<ProductRecommendation> projectRecommendations(
            List<String> selectedCodes, SharedProductCatalogReader.CatalogSnapshot snapshot, boolean catalogSelection) {
        List<ProductRecommendation> recommendations = new java.util.ArrayList<>();
        for (String code : selectedCodes) {
            var matches = snapshot.products().stream().filter(product -> product.code().equals(code)).toList();
            if (matches.size() == 1) {
                var product = matches.get(0);
                var capability = com.mobileagent.app.mock.ProductCatalog.capabilityOf(product);
                recommendations.add(new ProductRecommendation(product.code(), product.name(),
                        product.riskLevel(), product.riskLabel(), product.yieldText(), product.term(),
                        product.minInvest(), product.fee(), product.assets(), capability == null ? null : capability.code(),
                        catalogSelection && capability == com.mobileagent.app.mock.ProductCatalog.PurchaseCapability.PURCHASABLE));
            }
        }
        return List.copyOf(recommendations);
    }

    private static boolean exceeds(String value, int maxLength) {
        return value != null && value.length() > maxLength;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static boolean loopback(String address) {
        try {
            return address != null && InetAddress.getByName(address).isLoopbackAddress();
        } catch (java.net.UnknownHostException invalid) {
            return false;
        }
    }
}
