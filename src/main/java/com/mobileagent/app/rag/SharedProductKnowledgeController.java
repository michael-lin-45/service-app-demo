package com.mobileagent.app.rag;

import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.i18n.RecommendationProjector;
import com.mobileagent.app.rag.adapter.SharedProductCatalogReader;
import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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
            String yieldText, String term, String minInvest, String fee, String assets) { }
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
        var evidence = ProductKnowledgeEvidence.from(input.productName(),
                knowledge.retrieve(input.productName(), input.question()));
        evidence.record("workflow");
        return ResponseEntity.ok(evidence);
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
            List<String> recommendationLines = recommendationLines(result.message());
            List<ProductRecommendation> recommendations = projectRecommendations(recommendationLines, snapshot);
            if (!recommendationLines.isEmpty() && recommendations.size() != recommendationLines.size()) {
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body(unavailableResponse(catalogVersion));
            }
            String status = recommendationLines.isEmpty() ? "EMPTY" : "COMPLETED";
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

    private static List<String> recommendationLines(String message) {
        if (message == null || message.isBlank()) {
            return List.of();
        }
        return message.lines().map(String::strip).filter(line -> line.startsWith("- "))
                .map(line -> line.substring(2)).toList();
    }

    private static List<ProductRecommendation> projectRecommendations(
            List<String> recommendationLines, SharedProductCatalogReader.CatalogSnapshot snapshot) {
        List<ProductRecommendation> recommendations = new java.util.ArrayList<>();
        for (String productLine : recommendationLines) {
            var product = RecommendationProjector.findProductFromLine(productLine, snapshot.products());
            if (product != null) {
                recommendations.add(new ProductRecommendation(product.code(), product.name(),
                        product.riskLevel(), product.riskLabel(), product.yieldText(), product.term(),
                        product.minInvest(), product.fee(), product.assets()));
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
