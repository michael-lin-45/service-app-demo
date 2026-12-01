/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.BankDemoCallerVerifier;
import com.bankdemo.jiuwen.result.BankDemoSessionOwnership;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openjiuwen.service.adapters.common.middleware.redis.JedisPooledRuntimeRedisClient;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import redis.clients.jedis.JedisPooled;

/** Opt-in C-11 admission through the bank's caller verifier and durable session authority. */
@RestController
@ConditionalOnProperty(prefix = "workflow.bank.identity", name = "enabled", havingValue = "true")
final class WorkflowBankIdentityAdmission {
    private static final int MAX_CATALOG_BYTES = 1024 * 1024;
    private static final JsonMapper CATALOG = JsonMapper.builder()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();

    private final BankDemoSessionOwnership ownership;
    private final Runnable closeStore;

    @Autowired
    WorkflowBankIdentityAdmission(
            @Value("${workflow.bank.identity.deployment-kind}") String deploymentKind,
            @Value("${workflow.bank.identity.catalog-file}") String catalogFile,
            @Value("${workflow.bank.identity.redis-host}") String redisHost,
            @Value("${workflow.bank.identity.redis-port}") int redisPort) {
        var catalog = Path.of(catalogFile);
        if (!catalog.isAbsolute() || !"127.0.0.1".equals(redisHost)
                || redisPort < 1024 || redisPort > 65535 || redisPort == 6379) {
            throw new IllegalArgumentException("BANK_DEMO_IDENTITY_CONFIGURATION_INVALID");
        }
        Clock clock = Clock.systemUTC();
        var verifier = new BankDemoCallerVerifier(deploymentKind, WorkflowBankApplication.SYSTEM_KEY,
                () -> loadCatalog(catalog), clock);
        var redis = new JedisPooled(redisHost, redisPort);
        ownership = new BankDemoSessionOwnership(new JedisPooledRuntimeRedisClient(redis), verifier, clock);
        closeStore = redis::close;
    }

    WorkflowBankIdentityAdmission(BankDemoSessionOwnership ownership) {
        this.ownership = ownership;
        closeStore = () -> { };
    }

    private static List<BankDemoCallerVerifier.Credential> loadCatalog(Path path) {
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(MAX_CATALOG_BYTES + 1);
            if (bytes.length > MAX_CATALOG_BYTES) {
                throw new IOException("catalog exceeds size limit");
            }
            return CATALOG.readValue(bytes, new TypeReference<>() {});
        } catch (IOException failure) {
            throw new IllegalStateException("BANK_DEMO_CATALOG_UNAVAILABLE");
        }
    }

    @PostMapping(value = "/api/jiuwen/workflow-bank/sessions", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> createSession(HttpServletRequest request, @RequestBody(required = false) Map<String, Object> payload) {
        String creationRequest = payload != null && payload.keySet().equals(Set.of("creationRequest"))
                && payload.get("creationRequest") instanceof String reference ? reference : null;
        try {
            var created = ownership.createNewSession(authorization(request), creationRequest);
            return ResponseEntity.status(created.replayed() ? 200 : 201)
                    .body(Map.of("sessionId", created.sessionId(), "replayed", created.replayed()));
        } catch (BankDemoCallerVerifier.Failure failure) {
            return refusal(failure);
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Map.of("reason", "BANK_DEMO_CREATION_REQUEST_INVALID"));
        }
    }

    void requireOwner(HttpServletRequest request, String sessionId) {
        ownership.requireOwner(authorization(request), sessionId);
    }

    private static String authorization(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        var headers = request.getHeaders(HttpHeaders.AUTHORIZATION);
        if (headers == null || !headers.hasMoreElements()) {
            return null;
        }
        String authorization = headers.nextElement();
        return headers.hasMoreElements() ? null : authorization;
    }

    static ResponseEntity<?> refusal(BankDemoCallerVerifier.Failure failure) {
        int status = switch (failure.kind()) {
            case UNAUTHENTICATED -> 401;
            case FORBIDDEN -> 403;
            case UNAVAILABLE -> 503;
        };
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("reason", failure.getMessage()));
    }

    @PreDestroy
    void close() {
        closeStore.run();
    }
}
