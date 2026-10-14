/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.acceptance;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.example.bankintent.acceptance.support.A2aServiceClient;
import com.openjiuwen.example.bankintent.acceptance.support.DriveResult;
import com.openjiuwen.example.bankintent.acceptance.support.LogTailProbe;
import com.openjiuwen.example.bankintent.acceptance.support.SutStack;
import com.openjiuwen.example.bankintent.acceptance.support.TlsMaterialGenerator;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

/**
 * FEAT-043 D 族出站 TLS 负向复验（feat043 profile 真实 6-agent 链路）。
 *
 * <p>下游 balance 通过 {@code application-feat043-mtls.yml}（{@code client-auth=need} + 信任意图
 * 客户端证书）切换 mTLS 变体；意图出站 {@code key-store} 通过 {@code BALANCE_TLS_KEY_STORE} 环境
 * 变量注入，验证出站 mTLS 握手成功（D2）与缺客户端证书失败于握手（D3）。
 *
 * @since 0.1.2
 */
@Tag("feat-043")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Feat043OutboundTlsNegativeAcceptanceTest {
    private static final String INTENT_URL = "http://127.0.0.1:18200";

    private static final String AUTH_MARKER = "BANK_DEMO_A2A_AUTH";

    private static final String BALANCE_MTLS_PROFILE = "feat043,feat043-mtls";

    private Path root;
    private SutStack stack;
    private A2aServiceClient client;
    private LogTailProbe balanceLog;

    @BeforeAll
    void startSut() throws Exception {
        root = Path.of(System.getProperty("bankintent.sut.root", "..")).toAbsolutePath().normalize();
        TlsMaterialGenerator.generate(root.resolve("target").resolve("feat043-tls"));
        stack = new SutStack(root, true);
        stack.startAll();
        client = new A2aServiceClient(INTENT_URL);
        balanceLog = new LogTailProbe(stack.logFile("balance"));
    }

    @AfterAll
    void stopSut() {
        stack.close();
    }

    private String newContext(String slug) {
        return "ctx-feat043-" + slug + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static void assertCompleted(DriveResult result) {
        assertThat(result.state()).as("应 COMPLETED，事件=%s", result.rawText())
                .isEqualTo(DriveResult.TaskState.COMPLETED);
    }

    @Disabled("上游缺陷：A2AAgentCardDiscovery 用裸 RestClient 不携带出站 mTLS 客户端证书，"
            + "balance client-auth=need 时 card 发现已 certificate_required 失败，"
            + "端到端 mTLS 成功路径无法复验；缺证书负向由 D3 覆盖")
    @Test
    @DisplayName("D2 mTLS 客户端证书到达真实握手")
    void d2_mtlsClientCertificate() throws Exception {
        TlsMaterialGenerator.ClientMaterial material = TlsMaterialGenerator.generateClientMaterial(
                root.resolve("target").resolve("feat043-tls"));
        stack.setMtlsClient(material);
        stack.restartWithEnv("balance", Map.of("SPRING_PROFILES_ACTIVE", BALANCE_MTLS_PROFILE));
        stack.restartIntentWithEnv(Map.of(
                "BALANCE_TLS_KEY_STORE", material.clientKeyStore().toUri().toString(),
                "BALANCE_TLS_KEY_STORE_PASSWORD", TlsMaterialGenerator.STORE_PASSWORD,
                "BALANCE_TLS_KEY_STORE_TYPE", "PKCS12"));
        try {
            DriveResult result = client.send(newContext("d2"), null, "查询我的账户余额");
            assertCompleted(result);
            assertThat(result.anyContains("12800")).as("mTLS 握手成功应返回余额").isTrue();
        } finally {
            stack.restartIntentWithEnv(Map.of());
            stack.setMtlsClient(null);
            stack.restartWithEnv("balance", Map.of("SPRING_PROFILES_ACTIVE", "feat043"));
        }
    }

    @Test
    @DisplayName("D3 mTLS 缺客户端证书失败于发送前：下游零业务请求")
    void d3_mtlsMissingClientCertificate() throws Exception {
        TlsMaterialGenerator.ClientMaterial material = TlsMaterialGenerator.generateClientMaterial(
                root.resolve("target").resolve("feat043-tls"));
        stack.setMtlsClient(material);
        stack.restartWithEnv("balance", Map.of("SPRING_PROFILES_ACTIVE", BALANCE_MTLS_PROFILE));
        stack.restartIntentWithEnv(Map.of());
        try {
            int balanceBefore = balanceLog.count(AUTH_MARKER);
            DriveResult result = client.send(newContext("d3"), null, "查询我的账户余额");
            assertThat(result.anyContains("12800")).as("缺客户端证书不得返回余额").isFalse();
            assertThat(balanceLog.count(AUTH_MARKER))
                    .as("mTLS 缺证书应失败于握手，下游零业务请求").isEqualTo(balanceBefore);
        } finally {
            stack.restartIntentWithEnv(Map.of());
            stack.setMtlsClient(null);
            stack.restartWithEnv("balance", Map.of("SPRING_PROFILES_ACTIVE", "feat043"));
        }
    }

    @Test
    @DisplayName("D5 协议无交集：intent TLSv1.2 对下游 TLSv1.3-only 握手失败，下游零业务请求")
    void d5_protocolNoOverlap() {
        stack.restartWithEnv("balance", Map.of("SPRING_PROFILES_ACTIVE", "feat043,feat043-tls13"));
        stack.restartIntentWithEnv(Map.of("BALANCE_TLS_PROTOCOLS", "TLSv1.2"));
        try {
            int balanceBefore = balanceLog.count(AUTH_MARKER);
            DriveResult result = client.send(newContext("d5"), null, "查询我的账户余额");
            assertThat(result.anyContains("12800")).as("协议无交集不得返回余额").isFalse();
            assertThat(balanceLog.count(AUTH_MARKER))
                    .as("协议无交集应失败于握手，下游零业务请求").isEqualTo(balanceBefore);
        } finally {
            stack.restartIntentWithEnv(Map.of());
            stack.restartWithEnv("balance", Map.of("SPRING_PROFILES_ACTIVE", "feat043"));
        }
    }

    @Test
    @DisplayName("D4 协议限制：intent 出站限制 TLSv1.2，下游兼容时握手成功（协商协议精确值由上游单元测试覆盖）")
    void d4_protocolRestrictionCompatible() {
        stack.restartIntentWithEnv(Map.of("BALANCE_TLS_PROTOCOLS", "TLSv1.2"));
        try {
            DriveResult result = client.send(newContext("d4"), null, "查询我的账户余额");
            assertCompleted(result);
            assertThat(result.anyContains("12800")).as("协议限制 TLSv1.2 与下游兼容时应成功").isTrue();
        } finally {
            stack.restartIntentWithEnv(Map.of());
        }
    }
}