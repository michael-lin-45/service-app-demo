/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.acceptance;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.example.bankintent.acceptance.support.A2aHttpProbe;
import com.openjiuwen.example.bankintent.acceptance.support.SutStack;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.nio.file.Path;
import java.util.Map;

/**
 * FEAT-043 B 族入站授权验收：下游 Agent 启用 deny-all 授权器（{@code feat043-auth} profile）后，
 * a2a/rpc、agent-card/read、a2a-push-callback/receive 三类入站请求均应被拒返回 403，
 * 验证入站授权链路在下游真实生效。
 *
 * @since 0.1.2
 */
@Tag("feat-043")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Feat043IngressAuthorizationAcceptanceTest {
    private static final String AUTH_PROFILE = "feat043,feat043-auth";

    private static final String BALANCE = "https://127.0.0.1:18201";

    private Path root;
    private SutStack stack;

    @BeforeAll
    void startSut() {
        root = Path.of(System.getProperty("bankintent.sut.root", "..")).toAbsolutePath().normalize();
        stack = new SutStack(root, true);
        stack.startAll();
    }

    @AfterAll
    void stopSut() {
        stack.close();
    }

    @Test
    @DisplayName("B1 入站授权拒绝 a2a/rpc：SendMessage 返回 403")
    void b1_a2aRpcDenied403() {
        stack.restartWithEnv("balance", Map.of("SPRING_PROFILES_ACTIVE", AUTH_PROFILE));
        try {
            int status = A2aHttpProbe.postStatus(BALANCE + "/a2a", true,
                    "{\"jsonrpc\":\"2.0\",\"method\":\"message/send\",\"params\":{},\"id\":1}");
            assertThat(status).as("a2a/rpc 授权拒绝应返回 403").isEqualTo(403);
        } finally {
            stack.restartWithEnv("balance", Map.of("SPRING_PROFILES_ACTIVE", "feat043"));
        }
    }

    @Test
    @DisplayName("B2 入站授权拒绝 agent-card/read：Agent Card 返回 403")
    void b2_agentCardReadDenied403() {
        stack.restartWithEnv("balance", Map.of("SPRING_PROFILES_ACTIVE", AUTH_PROFILE));
        try {
            int status = A2aHttpProbe.status(BALANCE + "/.well-known/agent-card.json", true);
            assertThat(status).as("agent-card/read 授权拒绝应返回 403").isEqualTo(403);
        } finally {
            stack.restartWithEnv("balance", Map.of("SPRING_PROFILES_ACTIVE", "feat043"));
        }
    }

    @Test
    @DisplayName("B3 入站授权拒绝 a2a-push-callback/receive：push callback 返回 403")
    void b3_pushCallbackReceiveDenied403() {
        stack.restartWithEnv("balance", Map.of("SPRING_PROFILES_ACTIVE", AUTH_PROFILE));
        try {
            // 合法 shape：jsonrpc 2.0 + result.task，但授权层应先拦截返回 403，不进入业务
            String callbackBody = "{\"jsonrpc\":\"2.0\","
                    + "\"result\":{\"task\":{\"id\":\"b3-task\",\"contextId\":\"ctx-b3\","
                    + "\"status\":{\"state\":\"TASK_STATE_COMPLETED\"}}},\"notificationId\":\"b3-notif\"}";
            int status = A2aHttpProbe.postStatus(BALANCE + "/a2a/push-notifications/callback", true, callbackBody);
            assertThat(status).as("a2a-push-callback/receive 授权拒绝应返回 403").isEqualTo(403);
        } finally {
            stack.restartWithEnv("balance", Map.of("SPRING_PROFILES_ACTIVE", "feat043"));
        }
    }
}