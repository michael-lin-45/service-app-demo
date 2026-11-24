/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class WorkflowBankLocalDemoBusinessModeTest {
    private static MockEnvironment allowedEnvironment() {
        return new MockEnvironment().withProperty("server.address", "127.0.0.1");
    }

    @Test
    void rejectsStartupWhenServerIsNotBoundToIpv4Loopback() {
        var environment = allowedEnvironment().withProperty("server.address", "0.0.0.0");
        assertThatThrownBy(() -> new WorkflowBankLocalDemoBusinessMode(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("LOCAL_DEMO_LOOPBACK_BIND_REQUIRED");
    }

    @Test
    void rejectsObservationOwnerConfiguration() {
        var environment = allowedEnvironment().withProperty("workflow.bank.otlp.endpoint", "http://127.0.0.1:4317");
        assertThatThrownBy(() -> new WorkflowBankLocalDemoBusinessMode(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("LOCAL_DEMO_OBSERVATION_OWNER_CONFLICT");
    }

    @Test
    void deniesNonLoopbackRequestsAndAdmitsLoopbackRequests() throws Exception {
        var mode = new WorkflowBankLocalDemoBusinessMode(allowedEnvironment());
        var passed = new AtomicBoolean();
        var remote = new MockHttpServletRequest();
        remote.setRemoteAddr("192.0.2.11");
        var remoteResponse = new MockHttpServletResponse();
        mode.doFilter(remote, remoteResponse, (request, response) -> passed.set(true));
        assertThat(remoteResponse.getStatus()).isEqualTo(403);
        assertThat(remoteResponse.getContentAsString()).contains("LOCAL_DEMO_LOOPBACK_ONLY");
        assertThat(passed).isFalse();

        var local = new MockHttpServletRequest();
        local.setRemoteAddr("127.0.0.1");
        mode.doFilter(local, new MockHttpServletResponse(), (request, response) -> passed.set(true));
        assertThat(passed).isTrue();
    }
}
