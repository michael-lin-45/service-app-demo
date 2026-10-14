/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.acceptance;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.example.bankintent.acceptance.support.A2aHttpProbe;
import com.openjiuwen.example.bankintent.acceptance.support.A2aServiceClient;
import com.openjiuwen.example.bankintent.acceptance.support.DriveResult;
import com.openjiuwen.example.bankintent.acceptance.support.SutStack;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.nio.file.Path;
import java.util.UUID;

/**
 * FEAT-043「未启用安全能力保留存量行为 / 不新增 tenant」—— 兼容与边界负向验收测试。
 *
 * <p>以 {@link SutStack} 的<b>默认 profile</b>（plaintext，等价「未启用安全能力」）拉起全套
 * 服务，验证 G1 入站兼容（SendMessage 返回标准 Task 结构）与 G2 tenant 负向
 * （带/不带 tenant 返回同结构、不新增 {@code /a2a/{tenant}} 路由）。
 *
 * <p>真实 LLM + 真实 Reranker；完整业务链路依赖 {@code application-intent_local.yml} 凭据。
 *
 * @since 0.1.2
 */
@Tag("feat-043")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Feat043CompatAcceptanceTest {
    private static final String INTENT_URL = "http://127.0.0.1:18200";

    private Path root;
    private SutStack stack;
    private A2aServiceClient client;

    @BeforeAll
    void startSut() {
        root = Path.of(System.getProperty("bankintent.sut.root", "..")).toAbsolutePath().normalize();
        stack = new SutStack(root, false);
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

    private static void assertCompleted(DriveResult result) {
        assertThat(result.state()).as("应 COMPLETED，事件=%s", result.rawText())
                .isEqualTo(DriveResult.TaskState.COMPLETED);
    }

    @Test
    @DisplayName("G1 未启用安全能力时 SendMessage 返回标准 Task 结构（message/parts 齐全）")
    void g1_plaintextSendMessageReturnsStandardTask() {
        DriveResult result = client.send(newContext("g1"), null, "查询我的账户余额");
        assertCompleted(result);
        assertThat(result.anyContains("12800")).as("业务结果应正常返回（余额 12800）").isTrue();
        assertThat(result.taskId()).as("应返回标准 Task 的 taskId").isNotBlank();
    }

    @Test
    @DisplayName("G2 带 tenant 与不带 tenant 返回同结构，/a2a/{tenant} 路径不支持")
    void g2_tenantDoesNotChangeBehavior() {
        DriveResult without = client.send(newContext("g2a"), null, "查询我的账户余额");
        DriveResult with = client.sendWithTenant(newContext("g2b"), "查询我的账户余额", "tenant-123");

        assertCompleted(without);
        assertCompleted(with);
        assertThat(without.anyContains("12800")).as("不带 tenant 应返回余额").isTrue();
        assertThat(with.anyContains("12800")).as("带 tenant 不应改变结果（仍返回余额）").isTrue();

        int tenantPathStatus = A2aHttpProbe.status(INTENT_URL + "/a2a/tenant-123", false);
        assertThat(tenantPathStatus).as("/a2a/{tenant} 路由应不支持（非 200）").isNotEqualTo(200);
    }
}