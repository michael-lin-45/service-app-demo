package com.mobileagent.app.rag;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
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
    private final RagKnowledgeService knowledge;
    private final byte[] authorization;

    public SharedProductKnowledgeController(RagKnowledgeService knowledge,
            @Value("${bank.shared-rag.token:${BANK_SHARED_RAG_TOKEN:}}") String token) {
        if (!token.matches("[A-Za-z0-9_-]{24,}")) {
            throw new IllegalArgumentException("Shared product RAG requires a dedicated token");
        }
        this.knowledge = knowledge;
        this.authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
    }

    record Lookup(String productName, String question) { }

    @PostMapping("/internal/bank/product-knowledge")
    ResponseEntity<ProductKnowledgeEvidence> lookup(@RequestBody Lookup input, HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (!loopback(request.getRemoteAddr()) || header == null
                || !MessageDigest.isEqual(authorization, header.getBytes(StandardCharsets.UTF_8))) {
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

    private static boolean loopback(String address) {
        try {
            return address != null && InetAddress.getByName(address).isLoopbackAddress();
        } catch (java.net.UnknownHostException invalid) {
            return false;
        }
    }
}
