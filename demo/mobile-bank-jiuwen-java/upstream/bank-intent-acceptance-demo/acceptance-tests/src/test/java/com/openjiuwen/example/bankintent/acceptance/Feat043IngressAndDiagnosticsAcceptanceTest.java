/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.acceptance;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.example.bankintent.acceptance.support.A2aHttpProbe;
import com.openjiuwen.example.bankintent.acceptance.support.A2aServiceClient;
import com.openjiuwen.example.bankintent.acceptance.support.DriveResult;
import com.openjiuwen.example.bankintent.acceptance.support.LogTailProbe;
import com.openjiuwen.example.bankintent.acceptance.support.SutStack;
import com.openjiuwen.example.bankintent.acceptance.support.TlsMaterialGenerator;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * FEAT-043 入站 mTLS 与诊断安全复验（feat043 profile 真实 6-agent 链路）。
 *
 * <p>A2：下游 balance 切 {@code client-auth=need} 后，无合法客户端证书访问其入站入口须握手失败；
 * A3：intent 只监听单端口承载 A2A 与 /v1/query，无 A2A 专属端口；E2：出站 TLS 校验失败时
 * 诊断（响应与日志）不得泄露认证 token 明文。
 *
 * @since 0.1.2
 */
@Tag("feat-043")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Feat043IngressAndDiagnosticsAcceptanceTest {
    private static final String INTENT_URL = "http://127.0.0.1:18200";

    private static final String BALANCE_HTTPS = "https://127.0.0.1:18201";

    private static final String BALANCE_MTLS_PROFILE = "feat043,feat043-mtls";

    private Path root;
    private SutStack stack;
    private A2aServiceClient client;
    private LogTailProbe intentLog;
    private LogTailProbe balanceLog;

    @BeforeAll
    void startSut() throws Exception {
        root = Path.of(System.getProperty("bankintent.sut.root", "..")).toAbsolutePath().normalize();
        TlsMaterialGenerator.generate(root.resolve("target").resolve("feat043-tls"));
        stack = new SutStack(root, true);
        stack.startAll();
        client = new A2aServiceClient(INTENT_URL);
        intentLog = new LogTailProbe(stack.logFile("intent"));
        balanceLog = new LogTailProbe(stack.logFile("balance"));
    }

    @AfterAll
    void stopSut() {
        stack.close();
    }

    private String newContext(String slug) {
        return "ctx-feat043-" + slug + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @Test
    @DisplayName("A2 入站 mTLS：无合法客户端证书访问 client-auth=need 的下游各入口均握手失败")
    void a2_mtlsClientCertRequired() throws Exception {
        TlsMaterialGenerator.ClientMaterial material = TlsMaterialGenerator.generateClientMaterial(
                root.resolve("target").resolve("feat043-tls"));
        stack.setMtlsClient(material);
        stack.restartWithEnv("balance", Map.of("SPRING_PROFILES_ACTIVE", BALANCE_MTLS_PROFILE));
        try {
            assertThat(A2aHttpProbe.status(BALANCE_HTTPS + "/health", true))
                    .as("无客户端证书访问 client-auth=need 的 balance 应握手失败").isEqualTo(-1);
            assertThat(A2aHttpProbe.status(BALANCE_HTTPS + "/.well-known/agent-card.json", true))
                    .as("无客户端证书访问 agent-card 应握手失败").isEqualTo(-1);
        } finally {
            stack.setMtlsClient(null);
            stack.restartWithEnv("balance", Map.of("SPRING_PROFILES_ACTIVE", "feat043"));
        }
    }

    @Test
    @DisplayName("A3 单端口：intent 仅监听 18200 承载 /a2a 与 /v1/query，无 A2A 专属端口")
    void a3_noDedicatedA2aPort() {
        assertThat(A2aHttpProbe.status(INTENT_URL + "/health", false))
                .as("intent 应在 18200 上提供健康端点").isEqualTo(200);
        for (int port = 18206; port <= 18210; port++) {
            assertThat(A2aHttpProbe.status("http://127.0.0.1:" + port + "/health", false))
                    .as("intent 不应监听额外端口 %d", port).isEqualTo(-1);
        }
    }

    @Test
    @DisplayName("E2 出站 TLS 校验失败时诊断不得泄露认证 token 明文")
    void e2_failureDiagnosticsDoNotLeakCredentials() throws Exception {
        Path mismatched = TlsMaterialGenerator.generateMismatchedTrustStore(
                root.resolve("target").resolve("feat043-tls"));
        stack.restartIntentWithEnv(Map.of("FEAT043_TRUST_STORE", mismatched.toUri().toString()));
        try {
            int tokenLeaksBefore = intentLog.count("a2a-demo-token");
            DriveResult result = client.send(newContext("e2"), null, "查询我的账户余额");
            assertThat(result.anyContains("12800")).as("TLS 校验失败不得返回余额").isFalse();
            assertThat(result.rawText()).as("失败响应不得泄露 token").doesNotContain("a2a-demo-token");
            assertThat(intentLog.count("a2a-demo-token"))
                    .as("失败诊断日志不得泄露 token").isEqualTo(tokenLeaksBefore);
        } finally {
            stack.restartIntentWithEnv(Map.of());
        }
    }

    @Test
    @DisplayName("E1 认证材料仅限 HTTP 头：下游收到的 A2A 协议 body 不含 Authorization/Bearer")
    void e1_authMaterialConfinedToHeader() {
        DriveResult result = client.send(newContext("e1"), null, "查询我的账户余额");
        assertThat(result.anyContains("12800")).as("出站认证请求应正常返回余额").isTrue();
        balanceLog.awaitCount("balance 应收到带认证头的 /a2a 请求", 1, 15000, "BANK_DEMO_A2A_AUTH");
        List<String> authLines = balanceLog.lines().stream()
                .filter(line -> line.contains("BANK_DEMO_A2A_AUTH") && line.contains("body="))
                .toList();
        assertThat(authLines).as("应观测到 balance 收到 /a2a 请求的 body 记录").isNotEmpty();
        for (String line : authLines) {
            String body = line.substring(line.indexOf("body=") + "body=".length());
            assertThat(body).as("A2A 协议 body 不得包含 Authorization 头").doesNotContain("Authorization");
            assertThat(body).as("A2A 协议 body 不得包含 Bearer 凭证").doesNotContain("Bearer");
        }
    }
}