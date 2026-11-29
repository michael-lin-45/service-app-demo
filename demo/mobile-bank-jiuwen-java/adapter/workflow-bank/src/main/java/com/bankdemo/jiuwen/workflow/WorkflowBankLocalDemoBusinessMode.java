/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Explicit local-only business entry used when the observability owner is not registered. */
@Component
@ConditionalOnProperty(prefix = "workflow.bank.local-demo", name = "business-enabled", havingValue = "true")
final class WorkflowBankLocalDemoBusinessMode extends OncePerRequestFilter {
    private static final String OBSERVATION_CONFLICT = "LOCAL_DEMO_OBSERVATION_OWNER_CONFLICT";

    WorkflowBankLocalDemoBusinessMode(Environment environment) {
        if (!"127.0.0.1".equals(environment.getProperty("server.address", ""))) {
            throw new IllegalStateException("LOCAL_DEMO_LOOPBACK_BIND_REQUIRED");
        }
        if (environment.getProperty("workflow.bank.owner-registered", Boolean.class, false)
                || !environment.getProperty("workflow.bank.ingest-token", "").isBlank()
                || !environment.getProperty("workflow.bank.otlp.endpoint", "").isBlank()
                || environment.getProperty("workflow.bank.input-execution.observation-enabled", Boolean.class, false)
                || environment.getProperty("workflow.bank.business-result-capture.enabled", Boolean.class, false)
                || environment.getProperty("workflow.bank.readonly-context.enabled", Boolean.class, false)) {
            throw new IllegalStateException(OBSERVATION_CONFLICT);
        }
        List<String> observationOwners = List.of(
                "workflow.bank.genai-metrics.enabled",
                "workflow.bank.token-qualification.enabled",
                "workflow.bank.native-metrics.enabled",
                "workflow.bank.native-evidence.enabled",
                "bank.genai-metrics.enabled",
                "bank.native-model-observation.enabled",
                "bank.native-execution-meter.enabled");
        if (observationOwners.stream().anyMatch(key -> environment.getProperty(key, Boolean.class, false))) {
            throw new IllegalStateException(OBSERVATION_CONFLICT);
        }
        if (WorkflowBankDrain.enabled()
                || Boolean.parseBoolean(System.getenv("WORKFLOW_BANK_DRAIN_SESSION_DISPATCH"))) {
            throw new IllegalStateException(OBSERVATION_CONFLICT);
        }
        String otlpEndpoint = environment.getProperty("OTEL_EXPORTER_OTLP_ENDPOINT", "");
        if (!otlpEndpoint.isBlank()) {
            throw new IllegalStateException(OBSERVATION_CONFLICT);
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        if (!"127.0.0.1".equals(request.getRemoteAddr())) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"reason\":\"LOCAL_DEMO_LOOPBACK_ONLY\"}");
            return;
        }
        filterChain.doFilter(request, response);
    }
}
