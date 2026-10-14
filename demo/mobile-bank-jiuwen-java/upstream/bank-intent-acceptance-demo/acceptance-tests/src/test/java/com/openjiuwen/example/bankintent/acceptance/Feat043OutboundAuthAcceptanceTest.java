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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

/**
 * FEAT-043 C 族出站认证负向复验（feat043 profile 真实 6-agent 链路）。
 *
 * <p>通过给 intent 的 {@code ExternalAuthenticator} 注入 {@code BANK_DEMO_AUTH_MODE} /
 * {@code BANK_DEMO_A2A_AUTH_ENABLED} 环境变量切换 SPI 行为，验证出站认证的缓存、目标地址、
 * 失败不回退、query 参数拒绝与匿名 provider 路径。SPI 每次调用都会在 intent 日志打印
 * {@code A2A_AUTH_SPI target.url=...} 供 {@link LogTailProbe} 断言。
 *
 * <p>默认（无 env）等价正常 Bearer，不影响 C1/C2/D7 等既有正向场景。
 *
 * @since 0.1.2
 */
@Tag("feat-043")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Feat043OutboundAuthAcceptanceTest {
    private static final String INTENT_URL = "http://127.0.0.1:18200";

    private static final String AUTH_MARKER = "BANK_DEMO_A2A_AUTH";

    private static final String SPI_MARKER = "A2A_AUTH_SPI";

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

    private static void assertCompleted(DriveResult result) {
        assertThat(result.state()).as("应 COMPLETED，事件=%s", result.rawText())
                .isEqualTo(DriveResult.TaskState.COMPLETED);
    }

    @Test
    @DisplayName("C2 认证材料按目标调用 SPI（不同目标各自调用，target.url 区分目标）")
    void c2_authMaterialPerTarget() {
        int spiBefore = intentLog.count(SPI_MARKER);
        assertCompleted(client.send(newContext("c2a"), null, "查询我的账户余额"));
        assertCompleted(client.send(newContext("c2b"), null, "查询我的账户余额"));
        assertCompleted(client.send(newContext("c2c"), null, "推荐一款稳健的三个月理财"));
        int spiAfter = intentLog.count(SPI_MARKER);
        // 不同目标各自触发 SPI（target.url 分别指向 balance 18201 与 wealth-advisor 18203）
        assertThat(intentLog.count(SPI_MARKER, "18201"))
                .as("balance 目标应触发 SPI").isGreaterThanOrEqualTo(1);
        assertThat(intentLog.count(SPI_MARKER, "18203"))
                .as("wealth-advisor 目标应触发 SPI").isGreaterThanOrEqualTo(1);
        // SPI 确被调用（缓存计数语义由上游 A2ARemoteAgentClientSecurityTest 覆盖，
        // example 的 per-Task 部署使跨请求同键复用难以精确触发，此处观测调用次数而非请求数）
        assertThat(spiAfter).as("SPI 应被调用").isGreaterThan(spiBefore);
    }

    @Test
    @DisplayName("C3 认证目标地址一致性：SPI 收到 SDK 构造的有效 JSON-RPC 接口 URL")
    void c3_targetUrl() {
        int spiBefore = intentLog.count(SPI_MARKER);
        assertCompleted(client.send(newContext("c3"), null, "查询我的账户余额"));
        intentLog.awaitCount("SPI 应被调用", spiBefore + 1, 15000, SPI_MARKER);
        // target.url 应指向 balance 下游 JSON-RPC 接口（feat043 HTTPS），非 agent-card 发现基址
        assertThat(intentLog.count(SPI_MARKER, "target.url=https://127.0.0.1:18201"))
                .as("SPI 应收到 balance 目标的 JSON-RPC 接口 URL").isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("C5 认证器失败不回退匿名：下游零请求，结果不含余额")
    void c5_authenticatorFailure() {
        stack.restartIntentWithEnv(Map.of("BANK_DEMO_AUTH_MODE", "fail"));
        try {
            int balanceBefore = balanceLog.count(AUTH_MARKER);
            DriveResult result = client.send(newContext("c5"), null, "查询我的账户余额");
            assertThat(result.anyContains("12800")).as("认证失败不得返回余额").isFalse();
            assertThat(balanceLog.count(AUTH_MARKER))
                    .as("认证失败后下游应零请求（未降级匿名）").isEqualTo(balanceBefore);
        } finally {
            stack.restartIntentWithEnv(Map.of());
        }
    }

    @Test
    @DisplayName("C6 query 认证参数发送前拒绝：下游零请求")
    void c6_queryParamsRejected() {
        stack.restartIntentWithEnv(Map.of("BANK_DEMO_AUTH_MODE", "query"));
        try {
            int balanceBefore = balanceLog.count(AUTH_MARKER);
            DriveResult result = client.send(newContext("c6"), null, "查询我的账户余额");
            assertThat(result.anyContains("12800")).as("query 参数拒绝不得返回余额").isFalse();
            assertThat(balanceLog.count(AUTH_MARKER))
                    .as("query 参数发送前拒绝，下游应零请求").isEqualTo(balanceBefore);
        } finally {
            stack.restartIntentWithEnv(Map.of());
        }
    }

    @Test
    @DisplayName("C7 未提供认证 SPI 保留匿名 provider 路径：无 Authorization 头")
    void c7_anonymousWithoutSpi() {
        stack.restartIntentWithEnv(Map.of("BANK_DEMO_A2A_AUTH_ENABLED", "false"));
        try {
            int balanceBefore = balanceLog.count(AUTH_MARKER);
            DriveResult result = client.send(newContext("c7"), null, "查询我的账户余额");
            // 关闭认证 SPI 后仍走 TLS 匿名 provider 路径，调用成功且下游无 Authorization 头
            assertCompleted(result);
            assertThat(result.anyContains("12800")).as("匿名 provider 路径应成功返回余额").isTrue();
            balanceLog.awaitCount("下游应收到无认证头的请求", balanceBefore + 1, 15000,
                    AUTH_MARKER, "authorization=<none>");
        } finally {
            stack.restartIntentWithEnv(Map.of());
        }
    }
}
