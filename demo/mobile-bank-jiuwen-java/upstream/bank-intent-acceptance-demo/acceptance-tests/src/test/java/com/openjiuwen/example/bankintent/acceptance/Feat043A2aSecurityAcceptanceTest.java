/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.acceptance;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;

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
import java.util.Map;
import java.util.UUID;

/**
 * FEAT-043 A2A 安全通信与出站认证接入 —— 端到端验收测试。
 *
 * <p>以 {@link SutStack} 的 {@code feat043} profile 拉起五个下游 HTTPS 业务 Agent 与明文
 * {@code IntentBankRouter}，验证入口 {@code intent → 下游} 出站链路的目标 TLS 握手与
 * {@code Authorization} 认证 Header 注入/隔离。证书由 {@link TlsMaterialGenerator} 在 setUp
 * 时生成到 {@code <demo>/target/feat043-tls/}，不提交。
 *
 * <p>真实 LLM + 真实 Reranker；完整业务链路依赖 {@code application-intent_local.yml} 凭据。
 * 运行：{@code mvn -pl acceptance-tests test -Dgroups=feat-043}。
 *
 * @since 0.1.2
 */
@Tag("feat-043")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Feat043A2aSecurityAcceptanceTest {
    private static final String INTENT_URL = "http://127.0.0.1:18200";

    /** 与 IntentAgentApplication 的 {@code ExternalAuthenticator} 默认 token 一致。 */
    private static final String TOKEN = "a2a-demo-token";

    /** 下游 A2aAuthObservationFilter 的稳定日志 marker（避免测试耦合到 bank-demo-common 类型）。 */
    private static final String AUTH_MARKER = "BANK_DEMO_A2A_AUTH";
    private static final String AUTH_NEEDLE = "authorization=Bearer " + TOKEN;

    private static final String FALLBACK_REPLY = "未匹配到可执行的银行业务或本地能力，请补充说明。";

    private Path root;
    private SutStack stack;
    private A2aServiceClient client;
    private LogTailProbe intentLog;
    private LogTailProbe balanceLog;
    private LogTailProbe wealthAdvisorLog;

    @BeforeAll
    void startSut() throws Exception {
        root = Path.of(System.getProperty("bankintent.sut.root", "..")).toAbsolutePath().normalize();
        TlsMaterialGenerator.generate(root.resolve("target").resolve("feat043-tls"));
        stack = new SutStack(root, true);
        stack.startAll();
        client = new A2aServiceClient(INTENT_URL);
        intentLog = new LogTailProbe(stack.logFile("intent"));
        balanceLog = new LogTailProbe(stack.logFile("balance"));
        wealthAdvisorLog = new LogTailProbe(stack.logFile("wealth-advisor"));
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
    @DisplayName("C1 出站认证 Header 注入并到达 BalanceAgent（TLS+认证完整链路）")
    void c1_outboundAuthReachesBalance() {
        int authBefore = balanceLog.count(AUTH_MARKER, AUTH_NEEDLE);
        DriveResult result = client.send(newContext("c1"), null, "查询我的账户余额");
        assertCompleted(result);
        assertThat(result.anyContains("12800")).as("余额查询应经 TLS+认证链路返回 12800").isTrue();
        balanceLog.awaitCount("balance 应收到出站认证头", authBefore + 1, 15000, AUTH_MARKER, AUTH_NEEDLE);
        assertThat(intentLog.count("a2a_delegate")).as("入口应形成 a2a_delegate").isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("C2 出站认证 Header 到达 WealthAdvisorAgent（不同目标）")
    void c2_outboundAuthReachesWealthAdvisor() {
        int authBefore = wealthAdvisorLog.count(AUTH_MARKER, AUTH_NEEDLE);
        DriveResult result = client.send(newContext("c2"), null, "推荐一款稳健的三个月理财");
        assertCompleted(result);
        assertThat(result.anyContains("稳盈90天")).as("理财推荐应经 TLS+认证链路返回结果").isTrue();
        wealthAdvisorLog.awaitCount("wealth-advisor 应收到出站认证头", authBefore + 1, 15000,
                AUTH_MARKER, AUTH_NEEDLE);
    }

    @Test
    @DisplayName("D7 目标 TLS 校验失败不降级到明文/匿名")
    void d7_tlsVerificationFailureDoesNotDowngrade() throws Exception {
        Path mismatched = TlsMaterialGenerator
                .generateMismatchedTrustStore(root.resolve("target").resolve("feat043-tls"));
        stack.restartIntentWithEnv(Map.of("FEAT043_TRUST_STORE", mismatched.toUri().toString()));
        try {
            DriveResult result = client.send(newContext("d7"), null, "查询我的账户余额");
            assertThat(result.anyContains("12800")).as("TLS 校验失败不得返回余额").isFalse();
            assertThat(result.anyContains(FALLBACK_REPLY)).as("TLS 校验失败不得改写为 fallback").isFalse();
        } finally {
            stack.restartIntentWithEnv(Map.of());
        }
    }

    @Test
    @DisplayName("A1 A2A 与 /v1/query 共享服务端口与 TLS：HTTPS 三入口可达，明文被拒")
    void a1_sharedTlsPort() {
        String balanceHttps = "https://127.0.0.1:" + SutStack.BALANCE_PORT;
        JsonNode card = A2aHttpProbe.httpsAgentCard(balanceHttps);
        assertThat(card.isObject()).as("HTTPS Agent Card 应返回 JSON").isTrue();
        assertThat(A2aHttpProbe.status(balanceHttps + "/v1/query", true))
                .as("HTTPS /v1/query 应经 TLS 可达").isNotEqualTo(-1);
        assertThat(A2aHttpProbe.status(balanceHttps + "/a2a", true))
                .as("HTTPS /a2a 应经 TLS 可达").isNotEqualTo(-1);
        int plain = A2aHttpProbe.status(
                "http://127.0.0.1:" + SutStack.BALANCE_PORT + "/.well-known/agent-card.json", false);
        assertThat(plain).as("明文 HTTP 访问应被拒（非 200）").isNotEqualTo(200);
    }

    @Test
    @DisplayName("D1 目标 TrustStore 到达真实 TLS 握手（balance 端 https-jsse-nio 线程）")
    void d1_outboundTlsHandshake() {
        DriveResult result = client.send(newContext("d1"), null, "查询我的账户余额");
        assertCompleted(result);
        assertThat(result.anyContains("12800")).as("余额应经 TLS 链路返回").isTrue();
        assertThat(balanceLog.count("https-jsse-nio"))
                .as("balance 日志应出现 TLS 连接线程 https-jsse-nio").isGreaterThanOrEqualTo(1);
    }
}