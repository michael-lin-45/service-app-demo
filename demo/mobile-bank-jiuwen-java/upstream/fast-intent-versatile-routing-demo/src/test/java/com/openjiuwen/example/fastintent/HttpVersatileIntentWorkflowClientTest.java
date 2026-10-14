/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.intent.model.ProjectedMessage;
import com.openjiuwen.example.fastintent.matcher.HttpVersatileIntentWorkflowClient;
import com.openjiuwen.example.fastintent.matcher.VersatileIntentWorkflowClient.WorkflowCall;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/** HTTP transport governance is tested independently from SSE intent parsing. */
class HttpVersatileIntentWorkflowClientTest {
    private static final String SECRET = "Bearer test-secret";

    @Test
    void rejectsVariableOriginAndNeverFollowsRedirect() throws Exception {
        assertThatThrownBy(() -> client("http://{conversation_id}.example/intent", 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client("file:///tmp/intent", 1000))
                .isInstanceOf(IllegalArgumentException.class);

        AtomicInteger redirected = new AtomicInteger();
        HttpServer target = server();
        target.createContext("/target", exchange -> {
            redirected.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        target.start();
        HttpServer source = server();
        source.createContext("/source", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Location", url(target) + "/target");
            exchange.sendResponseHeaders(307, -1);
            exchange.close();
        });
        source.start();
        try {
            assertThatThrownBy(() -> client(url(source) + "/source", 1000).match("cid", "余额", List.of()))
                    .hasMessage("VERSATILE_HTTP_STATUS");
            assertThat(redirected).hasValue(0);
        } finally {
            stopServer(source);
            stopServer(target);
        }
    }

    @Test
    void encodesConversationIdWithoutChangingOrigin() throws Exception {
        HttpServer server = server();
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        server.createContext("/intent", exchange -> {
            path.set(exchange.getRequestURI().getRawPath());
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] response = "data: ok\n\n".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        server.start();
        try {
            var client = client(url(server) + "/intent/{conversation_id}", 1000);
            assertThat(client.match("../../evil?token=secret", "余额",
                    List.of(new ProjectedMessage("user", "余额")))).isEqualTo("data: ok\n\n");
            assertThat(path.get()).contains("%2F").doesNotContain("/evil");
            assertThat(body.get()).contains("余额").doesNotContain(SECRET);
            assertThat(authorization.get()).isEqualTo(SECRET);
        } finally {
            stopServer(server);
        }
    }

    @Test
    void totalDeadlineStopsDrippingResponseAndSupportsCancel() throws Exception {
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch secondReading = new CountDownLatch(1);
        AtomicInteger posts = new AtomicInteger();
        HttpServer server = server();
        server.createContext("/drip", exchange -> {
            int callNumber = posts.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                for (int index = 0; index < 50; index++) {
                    output.write('x');
                    output.flush();
                    reading.countDown();
                    if (callNumber == 2) {
                        secondReading.countDown();
                    }
                    Thread.sleep(25);
                }
            } catch (IOException | InterruptedException ignored) {
                // The client is expected to close the stream before the server finishes.
            }
        });
        server.start();
        try {
            var client = client(url(server) + "/drip", 160);
            long started = System.nanoTime();
            assertThatThrownBy(() -> client.match("cid-1", "余额", List.of()))
                    .hasMessage("VERSATILE_HTTP_TOTAL_TIMEOUT");
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(900));
            assertThat(reading.await(1, TimeUnit.SECONDS)).isTrue();
            WorkflowCall call = client(url(server) + "/drip", 2000).start("cid-2", "余额", List.of());
            assertThat(secondReading.await(1, TimeUnit.SECONDS)).isTrue();
            call.cancel();
            assertThatThrownBy(call::await).hasMessage("VERSATILE_HTTP_CANCELLED");
            assertThat(posts).hasValue(2);
        } finally {
            stopServer(server);
        }
    }

    @Test
    void httpFailureIsNotRetried() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        HttpServer server = server();
        server.createContext("/unauthorized", exchange -> {
            posts.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.start();
        if (!(LoggerFactory.getLogger(HttpVersatileIntentWorkflowClient.class) instanceof Logger logger)) {
            throw new IllegalStateException("Logback is required for this test");
        }
        Level priorLevel = logger.getLevel();
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        logger.addAppender(captured);
        logger.setLevel(Level.INFO);
        try {
            assertThatThrownBy(() -> client(url(server) + "/unauthorized?secret=private-value", 1000)
                    .match("cid", "sensitive-query", List.of())).hasMessage("VERSATILE_HTTP_STATUS");
            assertThat(posts).hasValue(1);
            String logs = captured.list.toString();
            assertThat(logs).contains("VERSATILE_HTTP_STATUS").doesNotContain(SECRET, "sensitive-query",
                    "private-value", "/unauthorized");
        } finally {
            logger.detachAppender(captured);
            logger.setLevel(priorLevel);
            stopServer(server);
        }
    }

    @Test
    void httpsRejectsUntrustedCertificateAndMismatchedHostname() throws Exception {
        KeyStore fixture = KeyStore.getInstance("PKCS12");
        // Insecure self-signed localhost identity with a known password; only for this test.
        char[] password = "changeit".toCharArray();
        try (var input = Objects.requireNonNull(getClass().getResourceAsStream("/versatile-localhost.p12"))) {
            fixture.load(input, password);
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(fixture, password);
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(fixture);
        SSLContext serverContext = SSLContext.getInstance("TLS");
        serverContext.init(keys.getKeyManagers(), null, null);
        SSLContext trustedContext = SSLContext.getInstance("TLS");
        trustedContext.init(null, trust.getTrustManagers(), null);

        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverContext));
        server.createContext("/intent", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] response = "data: ok\n\n".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        server.start();
        SSLSocketFactory original = HttpsURLConnection.getDefaultSSLSocketFactory();
        try {
            int port = server.getAddress().getPort();
            assertThatThrownBy(() -> client("https://localhost:" + port + "/intent", 5000)
                    .match("cid", "余额", List.of())).hasMessageContaining("SSLHandshakeException");

            HttpsURLConnection.setDefaultSSLSocketFactory(trustedContext.getSocketFactory());
            assertThat(client("https://localhost:" + port + "/intent", 5000)
                    .match("cid", "余额", List.of())).isEqualTo("data: ok\n\n");
            assertThatThrownBy(() -> client("https://127.0.0.1:" + port + "/intent", 5000)
                    .match("cid", "余额", List.of())).hasMessageContaining("SSLHandshakeException");
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(original);
            stopServer(server);
        }
    }

    private static HttpVersatileIntentWorkflowClient client(String endpoint, long totalMillis) {
        return new HttpVersatileIntentWorkflowClient(endpoint, Duration.ofSeconds(1), Duration.ofSeconds(1),
                Duration.ofMillis(totalMillis), SECRET);
    }

    private static HttpServer server() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(8),
                task -> {
                    Thread thread = Executors.defaultThreadFactory().newThread(task);
                    thread.setName("versatile-http-test");
                    thread.setDaemon(true);
                    thread.setUncaughtExceptionHandler((worker, error) ->
                            LoggerFactory.getLogger(HttpVersatileIntentWorkflowClientTest.class)
                                    .error("Test HTTP worker failed type={}", error.getClass().getSimpleName()));
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy()));
        return server;
    }

    private static void stopServer(HttpServer server) {
        server.stop(0);
        if (server.getExecutor() instanceof ExecutorService executor) {
            executor.shutdownNow();
        }
    }

    private static String url(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }
}
