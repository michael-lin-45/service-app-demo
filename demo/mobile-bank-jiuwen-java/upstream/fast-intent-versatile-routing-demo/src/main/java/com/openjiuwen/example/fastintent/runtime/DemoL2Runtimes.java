/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.runtime;

import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Existing Runtime and Versatile handoff auto-configuration, one L2 instance per target.
 *
 * @since 0.1.1
 */
public final class DemoL2Runtimes implements AutoCloseable {
    private final List<ConfigurableApplicationContext> contexts = new ArrayList<>();
    private final Map<String, URI> endpoints = new LinkedHashMap<>();

    public DemoL2Runtimes(MockWorkflowServer mock) {
        boolean initialized = false;
        try {
            for (String target : List.of("balance", "transfer", "hotel")) {
                Map<String, Object> config = new LinkedHashMap<>();
                config.put("server.address", "127.0.0.1");
                config.put("server.port", 0);
                config.put("spring.application.name", "fast-" + target);
                config.put("spring.main.banner-mode", "off");
                config.put("spring.jmx.enabled", false);
                config.put("openjiuwen.service.agent-id", target + "-agent");
                config.put("openjiuwen.service.a2a.public-url", "http://127.0.0.1:0");
                config.put("openjiuwen.service.query.legacy-path-enabled", true);
                config.put("openjiuwen.service.versatile.url-template", mock.url("agent_fast_" + target));
                config.put("openjiuwen.service.versatile.result-node-name", "ABCDEResponseNode");
                config.put("openjiuwen.service.versatile.timeout", "10s");
                config.put("openjiuwen.service.versatile.interrupt.signal-match", "need_user_input");
                config.put("openjiuwen.service.versatile.interrupt.prompt-get", "/data/question");
                config.put("openjiuwen.service.versatile.interrupt.input-requirement-get", "/data/input_schema");
                config.put("openjiuwen.service.versatile.interrupt.resume-token-get", "/data/resume_token");
                config.put("openjiuwen.service.versatile.handoff.enabled", true);
                config.put("openjiuwen.service.versatile.handoff.classify.event-type", "message");
                config.put("openjiuwen.service.versatile.handoff.classify.field-path", "/data/node_name");
                config.put("openjiuwen.service.versatile.handoff.classify.field-value[0]", "不在范围");
                config.put("openjiuwen.service.versatile.handoff.fields.handoff-type", "/data/node_name");
                config.put("openjiuwen.service.versatile.handoff.fields.intent-id", "/data/summary");
                config.put("openjiuwen.service.versatile.handoff.fields.dedup-key", "/data/createdTime");
                config.put("openjiuwen.service.versatile.handoff.signal.handoff-types[0]", "不在范围");
                var context = new SpringApplicationBuilder(L2Application.class).properties(config)
                        .registerShutdownHook(false).run();
                contexts.add(context);
                if (!(context instanceof ServletWebServerApplicationContext webContext)) {
                    throw new IllegalStateException("Expected a servlet web Runtime context");
                }
                int port = webContext.getWebServer().getPort();
                endpoints.put(target + "-agent", URI.create("http://127.0.0.1:" + port + "/a2a/"));
            }
            initialized = true;
        } finally {
            if (!initialized) {
                close();
            }
        }
    }

    /**
     * Returns the downstream agent endpoint mapping.
     *
     * @return immutable mapping of agent IDs to local A2A endpoints
     */
    public Map<String, URI> endpoints() {
        return Map.copyOf(endpoints);
    }

    /**
     * Closes the resources owned by this component.
     */
    public void close() {
        for (int i = contexts.size() - 1; i >= 0; i--) {
            contexts.get(i).close();
        }
        contexts.clear();
    }

    /**
     * Spring configuration for a local Versatile L2 Runtime.
     */
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "com.openjiuwen.service.adapters.agentcore.autoconfigure."
            + "AgentCoreAdaptersAutoConfiguration")
    public static class L2Application {
    }
}
