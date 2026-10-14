/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.acceptance;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.example.bankintent.acceptance.support.A2aServiceClient;
import com.openjiuwen.example.bankintent.acceptance.support.DriveResult;
import com.openjiuwen.example.bankintent.acceptance.support.SutStack;
import com.openjiuwen.example.bankintent.acceptance.support.TlsMaterialGenerator;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * FEAT-043 F1：callback 出站复用 HTTPS sender + A2A 标准 token。
 *
 * <p>给 intent 启用 push notification（{@code openjiuwen.service.a2a.push-notifications=true}），
 * 由测试驱动起一个复用 {@code server.p12} 证书的 HTTPS mock callback receiver，发一轮携带顶层
 * {@code pushNotificationConfig} 的 SendStreamingMessage；任务完成后 intent 的
 * {@link org.a2aproject.sdk.server.tasks.PushNotificationSender} 出站 POST callback，断言其经
 * HTTPS 到达 receiver 且携带 {@code Authorization: Bearer <token>}。mock receiver 证书被 intent
 * JVM 默认 truststore（{@code client-trust.p12}）信任，验证复用现有 HTTPS/TLS 而不新增
 * callback 级 trust-store/mTLS 配置。
 *
 * @since 0.1.2
 */
@Tag("feat-043")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Feat043PushNotificationCallbackAcceptanceTest {
    private static final String INTENT_URL = "http://127.0.0.1:18200";

    private Path root;
    private SutStack stack;
    private A2aServiceClient client;

    @BeforeAll
    void startSut() throws Exception {
        root = Path.of(System.getProperty("bankintent.sut.root", "..")).toAbsolutePath().normalize();
        TlsMaterialGenerator.generate(root.resolve("target").resolve("feat043-tls"));
        stack = new SutStack(root, true);
        stack.startAll();
        client = new A2aServiceClient(INTENT_URL);
    }

    @AfterAll
    void stopSut() {
        stack.close();
    }

    private String newContext(String slug) {
        return "ctx-feat043-" + slug + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @Test
    @DisplayName("F1 callback 复用 HTTPS sender + 标准 token：任务完成后 callback 经 HTTPS 到达")
    void f1_callbackOverHttpsWithToken() throws Exception {
        CallbackReceiver receiver = new CallbackReceiver(
                root.resolve("target").resolve("feat043-tls").resolve("server.p12"));
        String callbackUrl = "https://127.0.0.1:" + receiver.port() + "/a2a/push-notifications/callback";
        stack.restartIntentWithEnv(Map.of("OPENJIUWEN_SERVICE_A2A_PUSH_NOTIFICATIONS", "true"));
        try {
            DriveResult result = client.sendWithPushNotification(newContext("f1"), "查询我的账户余额",
                    callbackUrl, "f1-token");
            assertThat(receiver.await(180, TimeUnit.SECONDS))
                    .as("任务完成后 callback 应经 HTTPS 到达（DriveResult.state=%s）", result.state()).isTrue();
            assertThat(receiver.authorization()).as("callback 应携带 A2A 标准 Bearer token")
                    .isEqualTo("Bearer f1-token");
            assertThat(receiver.body()).as("callback body 应为 JSON-RPC 2.0 结果")
                    .contains("\"jsonrpc\"").contains("\"result\"");
        } finally {
            stack.restartIntentWithEnv(Map.of());
            receiver.stop();
        }
    }

    /** 复用 server.p12 证书的 HTTPS callback receiver，捕获 Authorization 与 body。 */
    private static final class CallbackReceiver {
        private final HttpsServer server;
        private final CountDownLatch latch = new CountDownLatch(1);
        private final AtomicReference<String> authorization = new AtomicReference<>();
        private final AtomicReference<String> body = new AtomicReference<>();

        CallbackReceiver(Path serverKeyStore) throws Exception {
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setHttpsConfigurator(new HttpsConfigurator(serverSslContext(serverKeyStore)));
            server.createContext("/a2a/push-notifications/callback", exchange -> {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] response = "{\"status\":\"accepted\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
                latch.countDown();
            });
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        boolean await(long seconds, TimeUnit unit) throws InterruptedException {
            return latch.await(seconds, unit);
        }

        String authorization() {
            return authorization.get();
        }

        String body() {
            return body.get();
        }

        void stop() {
            server.stop(0);
        }
    }

    private static SSLContext serverSslContext(Path serverKeyStore) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(serverKeyStore)) {
            keyStore.load(in, TlsMaterialGenerator.STORE_PASSWORD.toCharArray());
        }
        KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagerFactory.init(keyStore, TlsMaterialGenerator.STORE_PASSWORD.toCharArray());
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(keyManagerFactory.getKeyManagers(), null, null);
        return sslContext;
    }
}
