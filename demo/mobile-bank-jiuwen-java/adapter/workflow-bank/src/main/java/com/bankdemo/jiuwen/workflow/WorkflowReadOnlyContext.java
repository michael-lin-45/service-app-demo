package com.bankdemo.jiuwen.workflow;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import jakarta.servlet.http.HttpServletRequest;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Optional, single-owner demo context for the latest completed read-only recommendation. */
@Component
@ConditionalOnProperty(name = "workflow.bank.readonly-context.enabled", havingValue = "true")
final class WorkflowReadOnlyContext implements AutoCloseable {
    private static final String GATEWAY_HEADER = "X-Workflow-Readonly-Gateway";
    private static final String KEY_PREFIX = "bank:workflow:readonly:v1:";
    private static final int MAX_RECOMMENDATIONS = 32;
    private static final String CATALOG_REVISION = sha256(BankProductCatalog.all().toString());
    private static final List<String> CATALOG_CODES = BankProductCatalog.all().stream()
            .map(BankProductCatalog.Product::code).toList();

    private final RedissonClient client;
    private final String ownerHash;
    private final Duration retention;
    private final byte[] gatewayToken;

    WorkflowReadOnlyContext(@Value("${workflow.bank.readonly-context.redis-address:}") String address,
                            @Value("${workflow.bank.readonly-context.redis-db:10}") int database,
                            @Value("${workflow.bank.readonly-context.retention-seconds:600}") int retentionSeconds,
                            @Value("${server.address:}") String bankAddress,
                            @Value("${WORKFLOW_BANK_READONLY_CONTEXT_GATEWAY_TOKEN:}") String gatewayToken) {
        if (!"127.0.0.1".equals(bankAddress)) {
            throw new IllegalStateException("WORKFLOW_READ_ONLY_CONTEXT_LOOPBACK_BIND_REQUIRED");
        }
        if (!gatewayToken.matches("[0-9a-f]{64}")) {
            throw new IllegalStateException("WORKFLOW_READ_ONLY_CONTEXT_GATEWAY_TOKEN_REQUIRED");
        }
        String owner = AccountTruthProvider.configuredCustomerId();
        if (owner == null || owner.isBlank()) {
            throw new IllegalStateException("WORKFLOW_READ_ONLY_CONTEXT_OWNER_REQUIRED");
        }
        URI endpoint = URI.create(address);
        if (!"redis".equals(endpoint.getScheme()) || !"127.0.0.1".equals(endpoint.getHost())
                || endpoint.getPort() <= 0 || endpoint.getUserInfo() != null || endpoint.getQuery() != null
                || endpoint.getFragment() != null || !endpoint.getPath().isEmpty()
                || database < 1 || database > 15 || retentionSeconds < 1 || retentionSeconds > 600) {
            throw new IllegalStateException("WORKFLOW_READ_ONLY_CONTEXT_CONFIG_INVALID");
        }
        this.ownerHash = sha256(owner);
        this.retention = Duration.ofSeconds(retentionSeconds);
        this.gatewayToken = gatewayToken.getBytes(StandardCharsets.US_ASCII);
        Config config = new Config();
        config.setCodec(StringCodec.INSTANCE);
        config.useSingleServer().setAddress(endpoint.toString()).setDatabase(database)
                .setConnectionMinimumIdleSize(1).setConnectionPoolSize(2)
                .setSubscriptionConnectionMinimumIdleSize(1).setSubscriptionConnectionPoolSize(2);
        this.client = Redisson.create(config);
    }

    boolean admits(HttpServletRequest request) {
        if (!"127.0.0.1".equals(request.getRemoteAddr())) {
            return false;
        }
        var headers = request.getHeaders(GATEWAY_HEADER);
        if (!headers.hasMoreElements()) {
            return false;
        }
        String supplied = headers.nextElement();
        return !headers.hasMoreElements() && supplied.length() == gatewayToken.length
                && MessageDigest.isEqual(gatewayToken, supplied.getBytes(StandardCharsets.US_ASCII));
    }

    static boolean asksForFirstRecommendation(String message) {
        return "解读上一轮推荐的第一款".equals(message.strip())
                || "Explain the first product from the previous recommendation".equalsIgnoreCase(message.strip());
    }

    static Optional<List<String>> recommendationCodes(WorkflowBankHandler.Result result) {
        if (!BankWorkflowPlans.WEALTH.equals(result.planId()) || result.output() == null
                || result.output().getState() != com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED) {
            return Optional.empty();
        }
        var cards = WorkflowReadonlyCards.from(result.planId(), result.output().getResult());
        if (cards.size() != 1 || !(cards.get(0).get("products") instanceof List<?> products)) {
            return Optional.of(List.of());
        }
        var codes = products.stream().filter(Map.class::isInstance).map(Map.class::cast)
                .map(product -> product.get("code")).filter(String.class::isInstance).map(String.class::cast).toList();
        return Optional.of(codes.size() == products.size() && validCodes(codes) ? codes : List.of());
    }

    void remember(String sessionId, List<String> codes) {
        var record = client.<String>getBucket(key(sessionId));
        if (!validCodes(codes)) {
            record.delete();
            return;
        }
        record.set(CATALOG_REVISION + "|" + String.join(",", codes), retention);
    }

    Optional<String> firstCode(String sessionId) {
        String value = client.<String>getBucket(key(sessionId)).get();
        if (value == null || !value.startsWith(CATALOG_REVISION + "|")) {
            return Optional.empty();
        }
        List<String> codes = List.of(value.substring(CATALOG_REVISION.length() + 1).split(",", -1));
        return validCodes(codes) ? Optional.of(codes.get(0)) : Optional.empty();
    }

    private static boolean validCodes(List<String> codes) {
        return !codes.isEmpty() && codes.size() <= MAX_RECOMMENDATIONS && CATALOG_CODES.containsAll(codes)
                && codes.stream().distinct().count() == codes.size();
    }

    private String key(String sessionId) {
        return KEY_PREFIX + ownerHash + ":" + sha256(Objects.requireNonNull(sessionId));
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override
    public void close() {
        client.shutdown();
    }
}
