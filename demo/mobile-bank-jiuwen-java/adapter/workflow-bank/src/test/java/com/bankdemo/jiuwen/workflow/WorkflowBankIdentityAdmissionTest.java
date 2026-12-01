/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bankdemo.jiuwen.result.BankDemoCallerVerifier;
import com.bankdemo.jiuwen.result.BankDemoSessionOwnership;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class WorkflowBankIdentityAdmissionTest {
    private static final String BANK = "/api/jiuwen/workflow-bank";
    private static final String CREATION = "{\"creationRequest\":\"test-request\"}";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-02T00:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path data;
    private final Map<String, String> rows = new HashMap<>();
    private final AtomicReference<List<BankDemoCallerVerifier.Credential>> provisioned = new AtomicReference<>();
    private String alice;
    private String bob;
    private MockMvc protectedHttp;
    private MockMvc demoHttp;
    private WorkflowBankChatController protectedController;
    private WorkflowBankChatController demoController;

    @BeforeEach
    void fixture() throws Exception {
        alice = syntheticAuthorization();
        bob = syntheticAuthorization();
        provisioned.set(List.of(credential(alice, "alice"), credential(bob, "bob")));
        var verifier = new BankDemoCallerVerifier("DEMO_SIMULATION", WorkflowBankApplication.SYSTEM_KEY,
                provisioned::get, CLOCK);
        var ownership = new BankDemoSessionOwnership(memoryStore(), verifier, CLOCK);
        var admissions = new WorkflowBankIdentityAdmission(ownership);
        protectedController = controller();
        ReflectionTestUtils.setField(protectedController, "identityAdmission", admissions);
        protectedHttp = MockMvcBuilders.standaloneSetup(protectedController, admissions).build();
        demoController = controller();
        demoHttp = MockMvcBuilders.standaloneSetup(demoController).build();
    }

    @AfterEach
    void stopControllers() throws Exception {
        try {
            if (protectedController != null) {
                protectedController.shutdownTracer();
            }
        } finally {
            if (demoController != null) {
                demoController.shutdownTracer();
            }
        }
    }

    @Test
    void rejectsMissingAndAmbiguousCredentialsBeforeWritingOwnerRows() throws Exception {
        protectedHttp.perform(post(BANK + "/sessions").contentType(MediaType.APPLICATION_JSON).content(CREATION))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.reason").value("BANK_DEMO_AUTH_REQUIRED"));
        protectedHttp.perform(post(BANK + "/sessions").contentType(MediaType.APPLICATION_JSON).content(CREATION)
                        .header(HttpHeaders.AUTHORIZATION, alice, bob))
                .andExpect(status().isUnauthorized());
        protectedHttp.perform(post(BANK + "/sessions").contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, alice)
                        .content("{\"creationRequest\":\"test-request\",\"sessionId\":\"client-session\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.reason").value("BANK_DEMO_CREATION_REQUEST_INVALID"));
        assertThat(rows).isEmpty();
    }

    @Test
    void authenticatedCreationIsScopedAndReauthenticatedOnReplay() throws Exception {
        String aliceSession = create(alice);
        protectedHttp.perform(post(BANK + "/sessions").contentType(MediaType.APPLICATION_JSON).content(CREATION)
                        .header(HttpHeaders.AUTHORIZATION, alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true))
                .andExpect(jsonPath("$.sessionId").value(aliceSession));

        assertThat(create(bob)).isNotEqualTo(aliceSession);
        assertThat(rows).hasSize(4);
        provisioned.set(List.of(credential(bob, "bob")));

        protectedHttp.perform(post(BANK + "/sessions").contentType(MediaType.APPLICATION_JSON).content(CREATION)
                        .header(HttpHeaders.AUTHORIZATION, alice))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.reason").value("BANK_DEMO_AUTH_REJECTED"));
        assertThat(rows).hasSize(4);
    }

    @Test
    void chatChecksOwnerBeforeReachingTheExistingControllerReadinessGuard() throws Exception {
        String sessionId = create(alice);
        var chat = post(BANK + "/chat").queryParam("sessionId", sessionId)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"balance\"}");
        protectedHttp.perform(chat)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.reason").value("BANK_DEMO_AUTH_REQUIRED"));
        protectedHttp.perform(post(BANK + "/chat").queryParam("sessionId", sessionId)
                        .header(HttpHeaders.AUTHORIZATION, bob))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.reason").value("BANK_DEMO_SESSION_FORBIDDEN"));
        protectedHttp.perform(post(BANK + "/chat").queryParam("sessionId", "legacy-unowned-session")
                        .header(HttpHeaders.AUTHORIZATION, alice))
                .andExpect(status().isForbidden());
        protectedHttp.perform(post(BANK + "/chat").queryParam("sessionId", sessionId)
                        .header(HttpHeaders.AUTHORIZATION, alice))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.reason").value("OWNER_NOT_REGISTERED"));
        provisioned.set(List.of(credential(bob, "bob")));
        protectedHttp.perform(post(BANK + "/chat").queryParam("sessionId", sessionId)
                        .header(HttpHeaders.AUTHORIZATION, alice))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.reason").value("BANK_DEMO_AUTH_REJECTED"));
        assertThat(rows).hasSize(2);
    }

    @Test
    void demoProfileContinuesToUseTheOriginalChatReadinessGuard() throws Exception {
        demoHttp.perform(post(BANK + "/chat").queryParam("sessionId", "demo-session"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.reason").value("OWNER_NOT_REGISTERED"));
        demoHttp.perform(post(BANK + "/sessions").contentType(MediaType.APPLICATION_JSON).content(CREATION))
                .andExpect(status().isNotFound());
        assertThat(rows).isEmpty();
    }

    @Test
    void missingDeploymentConfigurationFailsClosedWhenIdentityModeIsEnabled() {
        try (var disabled = new AnnotationConfigApplicationContext()) {
            disabled.getEnvironment().getPropertySources().addFirst(new MapPropertySource("demo-mode",
                    Map.of("workflow.bank.identity.enabled", "false")));
            disabled.register(PropertySourcesPlaceholderConfigurer.class, WorkflowBankIdentityAdmission.class);
            disabled.refresh();
            assertThat(disabled.getBeansOfType(WorkflowBankIdentityAdmission.class)).isEmpty();
        }

        try (var enabled = new AnnotationConfigApplicationContext()) {
            enabled.getEnvironment().getPropertySources().addFirst(new MapPropertySource("identity-mode",
                    Map.of("workflow.bank.identity.enabled", "true")));
            enabled.register(PropertySourcesPlaceholderConfigurer.class, WorkflowBankIdentityAdmission.class);
            assertThatThrownBy(enabled::refresh)
                    .isInstanceOf(BeanCreationException.class)
                    .hasStackTraceContaining("workflow.bank.identity.deployment-kind");
        }
    }

    private WorkflowBankChatController controller() throws Exception {
        return new WorkflowBankChatController(false, "c11-test", "", "", data.toString(), "", 1.0,
                "deterministic", "", "", "test-model", "", "", "");
    }

    private String create(String authorization) throws Exception {
        String json = protectedHttp.perform(post(BANK + "/sessions").contentType(MediaType.APPLICATION_JSON)
                        .content(CREATION).header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.replayed").value(false))
                .andReturn().getResponse().getContentAsString();
        return new ObjectMapper().readTree(json).path("sessionId").asText();
    }

    private RuntimeRedisClient memoryStore() {
        // Only the Redis transport is in memory. The verifier, ownership and HTTP boundary all run.
        return (RuntimeRedisClient) Proxy.newProxyInstance(RuntimeRedisClient.class.getClassLoader(),
                new Class<?>[]{RuntimeRedisClient.class}, (proxy, method, args) -> {
                    if (!"eval".equals(method.getName())) {
                        throw new UnsupportedOperationException(method.getName());
                    }
                    List<?> keys = (List<?>) args[1];
                    String first = (String) keys.get(0);
                    String saved = rows.get(first);
                    if (keys.size() == 1) {
                        return saved == null ? List.of(false, -2L) : List.of(saved, -1L);
                    }
                    if (saved != null) {
                        return List.of(2L, saved);
                    }
                    var values = (Object[]) args[2];
                    rows.put(first, (String) values[0]);
                    rows.put((String) keys.get(1), (String) values[1]);
                    return List.of(1L, values[0]);
                });
    }

    private static String syntheticAuthorization() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return "Bearer " + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static BankDemoCallerVerifier.Credential credential(String authorization, String subject) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(authorization.substring(7).getBytes(StandardCharsets.UTF_8));
        return new BankDemoCallerVerifier.Credential(HexFormat.of().formatHex(digest), "test-issuer", subject, 1,
                true, CLOCK.millis() - 1_000, CLOCK.millis() + 30_000);
    }
}
