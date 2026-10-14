/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agents.intent.api.IntentSuite;
import com.openjiuwen.agents.intent.initializer.DefaultIntentInitializer;
import com.openjiuwen.agents.intent.model.CustomIntentRegistration;
import com.openjiuwen.agents.intent.model.IntentCatalogInput;
import com.openjiuwen.agents.intent.model.IntentDecision;
import com.openjiuwen.agents.intent.model.IntentDecisionStatus;
import com.openjiuwen.agents.intent.model.IntentMessageSnapshot;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.agents.intent.model.ProjectedMessage;
import com.openjiuwen.agents.intent.model.ReturnAction;
import com.openjiuwen.example.fastintent.matcher.BusinessMessageProjector;
import com.openjiuwen.example.fastintent.matcher.ExternalIntentIdMapping;
import com.openjiuwen.example.fastintent.matcher.HttpVersatileIntentWorkflowClient;
import com.openjiuwen.example.fastintent.matcher.VersatileIntentEventExtractor;
import com.openjiuwen.example.fastintent.matcher.VersatileWorkflowIntentMatcher;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * Verifies workflow SSE extraction, business projection and HTTP failure handling.
 *
 * @since 0.1.1
 */
class VersatileMatcherTest {
    private static final String VALID = "data: {\"data\":{\"node_name\":\"intent_result\""
            + ",\"is_finished\":true,\"summary\":\"BALANCE\"}}\n\n";

    @Test
    void acceptsOnlyCompletedSummaryAndSkipsIntermediateEvents() {
        VersatileIntentEventExtractor extractor = new VersatileIntentEventExtractor("intent_result");
        String partial = "data: {\"data\":{\"node_name\":\"intent_result\""
                + ",\"is_finished\":true,\"text\":\"TRANSFER\",\"agent_id\":\"wrong\""
                + ",\"response_content\":\"HOTEL\"}}\n\n";
        assertThat(extractor.extract(": keepalive\n\n" + partial + VALID)).isEqualTo("BALANCE");
        assertThat(extractor.extract(VALID.replace("\n", "\r\n"))).isEqualTo("BALANCE");
    }

    @Test
    void missingEmptyArrayMultivalueDuplicateAndTruncatedFail() {
        VersatileIntentEventExtractor extractor = new VersatileIntentEventExtractor("intent_result");
        for (String invalid : List.of("", VALID + VALID, VALID.stripTrailing(), VALID.replace("BALANCE", ""),
                VALID.replace("\"BALANCE\"", "[\"BALANCE\"]"), VALID.replace("BALANCE", "BALANCE,TRANSFER"),
                VALID.replace("true", "false"), "data: {broken}\n\n", VALID.replace("intent_result", "wrong"))) {
            assertThatThrownBy(() -> extractor.extract(invalid))
                    .isInstanceOf(com.openjiuwen.agents.intent.exception.IntentMatchException.class);
        }
    }

    @Test
    void mappingUsesCurrentCatalogAndNeverFallsBackOnProtocolFailure() {
        for (Map<String, String> mapping : List.of(Map.of("BALANCE", "balance"), Map.of("OTHER", "balance"),
                Map.of("BALANCE", "missing"))) {
            var matcher = new VersatileWorkflowIntentMatcher((q, m) -> VALID,
                    new VersatileIntentEventExtractor("intent_result"), new ExternalIntentIdMapping(mapping),
                    new BusinessMessageProjector(2, 10));
            IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.defaults())
                    .initializer(new DefaultIntentInitializer()).matcher(matcher).build();
            suite.replaceCatalog(new IntentCatalogInput(List.of(),
                    List.of(new CustomIntentRegistration("balance", "balance", c -> new ReturnAction("chosen"))),
                    new CustomIntentRegistration("fallback", "fallback", c -> {
                        throw new AssertionError("never fallback");
                    })));
            IntentDecision decision = suite.resolve(Map.of("semantic", "余额"), Map.of());
            assertThat(decision.status()).isEqualTo("balance".equals(mapping.get("BALANCE"))
                    ? IntentDecisionStatus.MATCHED
                    : IntentDecisionStatus.FAILED);
        }
    }

    @Test
    void projectionDropsSystemToolsMetadataAndLimitsBusinessHistory() {
        List<IntentMessageSnapshot> history = List.of(message("system", "secret prompt"), message("user", "old"),
                message("tool", "account secret"), message("assistant", "long answer"), message("user", "new query"));
        var projection = new BusinessMessageProjector(2, 4).project(history);
        assertThat(projection).containsExactly(new ProjectedMessage("assistant", "long"),
                new ProjectedMessage("user", "new "));
        assertThat(projection.toString()).doesNotContain("secret", "metadata");
        assertThatThrownBy(() -> projection.add(new ProjectedMessage("user", "late")))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void httpPostsBusinessProjectionAndHandlesStatusAndTimeout() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var executor = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(4),
                new ThreadPoolExecutor.CallerRunsPolicy());
        server.setExecutor(executor);
        AtomicReference<String> received = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        server.createContext("/ok", exchange -> {
            received.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] data = VALID.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, data.length);
            try (var output = exchange.getResponseBody()) {
                output.write(data);
            }
        });
        server.createContext("/bad", exchange -> {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.createContext("/slow", exchange -> {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));
            exchange.close();
        });
        server.start();
        try {
            String root = "http://127.0.0.1:" + server.getAddress().getPort();
            HttpVersatileIntentWorkflowClient client = client(root + "/ok", 1000);
            assertThat(client.match("余额", List.of(new ProjectedMessage("user", "余额")))).isEqualTo(VALID);
            assertThat(new ObjectMapper().readTree(received.get()).path("inputs").path("query").asText())
                    .isEqualTo("余额");
            assertThat(authorization.get()).isEqualTo("Bearer demo-secret");
            assertThatThrownBy(() -> client(root + "/bad", 1000).match("余额", List.of()))
                    .hasMessage("VERSATILE_HTTP_STATUS");
            assertThatThrownBy(() -> client(root + "/slow", 50).match("余额", List.of()))
                    .hasMessage("VERSATILE_HTTP_READ_TIMEOUT").hasMessageNotContaining("demo-secret");
        } finally {
            server.stop(0);
            executor.shutdownNow();
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    private static HttpVersatileIntentWorkflowClient client(String url, long readMillis) {
        return new HttpVersatileIntentWorkflowClient(URI.create(url), Duration.ofSeconds(1),
                Duration.ofMillis(readMillis), "Bearer demo-secret");
    }

    private static IntentMessageSnapshot message(String role, String content) {
        return new IntentMessageSnapshot(role, content, null, Map.of("token", "secret"), List.of(), null);
    }
}
