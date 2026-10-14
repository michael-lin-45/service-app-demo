/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.example.fastintent.matcher.HttpVersatileIntentWorkflowClient;
import com.openjiuwen.example.fastintent.runtime.DemoL2Runtimes;
import com.openjiuwen.example.fastintent.runtime.MockWorkflowServer;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Local-only executable demo; accepts business input, never arbitrary Runtime metadata.
 *
 * @since 0.1.1
 */
public final class FastIntentVersatileDemoApplication {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory
            .getLogger(FastIntentVersatileDemoApplication.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    private FastIntentVersatileDemoApplication() {
    }

    public static void main(String[] args) throws IOException {
        FastIntentDemoProperties properties;
        Model model;
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(ModelConfiguration.class)
                .web(WebApplicationType.NONE).bannerMode(Banner.Mode.OFF).properties(Map.of("spring.config.import",
                        "optional:file:./application-intent_local.yml", "spring.main.log-startup-info", "false"))
                .run(args)) {
            properties = context.getBean(FastIntentDemoProperties.class);
            model = properties.createModel();
        }
        int port = Integer.parseInt(System.getProperty("demo.port", "8088"));
        boolean enabled = Boolean.parseBoolean(System.getProperty("demo.fast.enabled", "true"));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        var executor = new ThreadPoolExecutor(8, 8, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(64),
                new ThreadPoolExecutor.CallerRunsPolicy());
        server.setExecutor(executor);
        MockWorkflowServer mock = new MockWorkflowServer();
        DemoL2Runtimes l2 = new DemoL2Runtimes(mock);
        String url = System.getProperty("demo.workflow.url", mock.url("agent_fast_intent"));
        DemoAssembly demo = new DemoAssembly(enabled,
                new HttpVersatileIntentWorkflowClient(url,
                        Duration.ofMillis(Long.getLong("demo.workflow.connectTimeoutMs", 2000L)),
                        Duration.ofMillis(Long.getLong("demo.workflow.readTimeoutMs", 5000L)),
                        Duration.ofMillis(Long.getLong("demo.workflow.totalTimeoutMs", 15000L)),
                        System.getenv("DEMO_WORKFLOW_AUTHORIZATION")),
                l2.endpoints(), System.getProperty("demo.workflow.resultNode", "意图返回"),
                Map.of(System.getProperty("demo.workflow.balanceExternalId", "BALANCE"), "a2a:balance-agent:balance",
                        System.getProperty("demo.workflow.transferExternalId", "TRANSFER"),
                        "a2a:transfer-agent:transfer", System.getProperty("demo.workflow.hotelExternalId", "HOTEL"),
                        "a2a:hotel-agent:hotel"),
                Integer.getInteger("demo.workflow.maxMessages", 12), Integer.getInteger("demo.workflow.maxChars", 2000),
                model, properties.getLlm().getMaxIterations(), properties.getLlm().getCompletionTimeout().toSeconds(),
                "target/fast-intent-workspace");
        server.createContext("/query", exchange -> handle(exchange, demo));
        Runner.start();
        Thread shutdownHook = Executors.defaultThreadFactory().newThread(() -> {
            server.stop(0);
            executor.shutdownNow();
            demo.close();
            l2.close();
            mock.close();
            Runner.stop();
        });
        shutdownHook.setName("fast-intent-demo-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        server.start();
        LOG.info("Fast intent demo: http://127.0.0.1:{}/query", port);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(FastIntentDemoProperties.class)
    static class ModelConfiguration {
    }

    private static void handle(HttpExchange exchange, DemoAssembly demo) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            send(exchange, 405, "application/json", "{}");
            return;
        }
        try {
            byte[] bytes = exchange.getRequestBody().readNBytes(65537);
            if (bytes.length > 65536) {
                send(exchange, 413, "application/json", "{}");
                return;
            }
            var body = JSON.readTree(bytes);
            String session = body.path("sessionId").asText();
            String query = body.path("query").asText();
            if (!session.matches("[a-zA-Z0-9_-]{1,80}") || query.isBlank()) {
                send(exchange, 400, "application/json", "{\"error\":\"sessionId and query required\"}");
                return;
            }
            ServeRequest request = new ServeRequest();
            request.setConversationId(session);
            request.setMessages(List.of(Map.of("role", "user", "content", query)));
            request.setMetadata(new LinkedHashMap<>(Map.of("runtime.parentTaskId", "demo-" + session)));
            request.setStream(body.path("stream").asBoolean(false));
            if (!request.isStream()) {
                send(exchange, 200, "application/json", JSON.writeValueAsString(demo.orchestrator.query(request)));
                return;
            }
            stream(exchange, demo, request);
        } catch (IOException | IllegalArgumentException | IllegalStateException exception) {
            send(exchange, 500, "application/json", "{\"error\":\"DEMO_EXECUTION_FAILED\"}");
        } finally {
            exchange.close();
        }
    }

    private static void stream(HttpExchange exchange, DemoAssembly demo, ServeRequest request) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.sendResponseHeaders(200, 0);
        try (var output = exchange.getResponseBody()) {
            demo.orchestrator.streamQuery(request, streamObserver(output));
        }
    }

    private static QueryStreamObserver streamObserver(java.io.OutputStream output) {
        return new QueryStreamObserver() {
            private boolean cancelled;

            private void write(Object value) {
                try {
                    output.write(("data: " + JSON.writeValueAsString(value) + "\n\n").getBytes(StandardCharsets.UTF_8));
                    output.flush();
                } catch (IOException exception) {
                    cancelled = true;
                }
            }

            /**
             * Processes the next query output chunk.
             *
             * @param chunk next query output chunk
             */
            public void onNext(QueryChunk chunk) {
                write(chunk);
            }

            /**
             * Receives stream completion; no additional output is required.
             */
            public void onComplete() {
            }

            /**
             * Handles a query stream failure.
             *
             * @param error failure reported by the query stream
             */
            public void onError(Throwable error) {
                write(Map.of("type", "error", "code", "DEMO_EXECUTION_FAILED"));
            }

            public boolean isCancelled() {
                return cancelled;
            }
        };
    }

    private static void send(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType + "; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
