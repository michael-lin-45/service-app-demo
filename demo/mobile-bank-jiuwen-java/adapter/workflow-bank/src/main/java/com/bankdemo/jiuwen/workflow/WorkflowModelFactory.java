package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/** The existing real provider factory, with an optional observation applied when the request obtains its model. */
final class WorkflowModelFactory {
    static final double DEFAULT_CONNECT_TIMEOUT_SECONDS = 10.0;
    static final double DEFAULT_STREAM_IDLE_SECONDS = 600.0;
    static final double ROUTING_HEADER_WAIT_SECONDS = 45.0;
    static final double CHAT_HEADER_WAIT_SECONDS = 65.0;
    static final double PRODUCT_HEADER_WAIT_SECONDS = 65.0;
    static final double GENERAL_HEADER_WAIT_SECONDS = 90.0;

    /** Returned only by the bank owner's enabled wrapper, never a configuration guessed from arbitrary lambdas. */
    interface ProviderStreamOptIn { java.time.Duration understandingBudget(String role); }
    private WorkflowModelFactory() {
    }

    static Supplier<Model> configured(String apiBase, String apiKey, String modelName,
            UnaryOperator<Model> observation) {
        return configured(apiBase, apiKey, modelName, false, observation);
    }

    static Supplier<Model> configured(String apiBase, String apiKey, String modelName,
            boolean enableThinking, UnaryOperator<Model> observation) {
        return configured(apiBase, apiKey, modelName, enableThinking, observation, false, GENERAL_HEADER_WAIT_SECONDS);
    }

    static Supplier<Model> routing(org.springframework.core.env.Environment environment, String role,
            String fallbackBase, String fallbackKey, String fallbackModel, UnaryOperator<Model> observation) {
        String prefix = "models." + role + ".";
        double defaultWait = "chat".equals(role) ? CHAT_HEADER_WAIT_SECONDS : ROUTING_HEADER_WAIT_SECONDS;
        double headerWait = resolveHeaderWaitSeconds(environment, role, "routing", defaultWait);
        return configured(WorkflowAgentHost.normalizeApiBase(environment.getProperty(prefix + "base-url", fallbackBase)),
                environment.getProperty(prefix + "api-key", fallbackKey),
                environment.getProperty(prefix + "model", fallbackModel),
                environment.getProperty("models.thinking.roles." + role, Boolean.class,
                        environment.getProperty("models.thinking.enabled", Boolean.class, false)),
                observation, true, headerWait);
    }

    static Supplier<Model> productRole(org.springframework.core.env.Environment environment, String role,
            String fallbackBase, String fallbackKey, String fallbackModel, UnaryOperator<Model> observation) {
        if (!java.util.Set.of("param-extract", "wealth-interpret").contains(role))
            throw new IllegalArgumentException("PRODUCT_MODEL_ROLE_REQUIRED");
        String prefix = "models." + role + ".";
        double headerWait = resolveHeaderWaitSeconds(environment, role, "product", PRODUCT_HEADER_WAIT_SECONDS);
        return configured(WorkflowAgentHost.normalizeApiBase(environment.getProperty(prefix + "base-url", fallbackBase)),
                environment.getProperty(prefix + "api-key", fallbackKey),
                environment.getProperty(prefix + "model", fallbackModel),
                environment.getProperty("models.thinking.roles." + role, Boolean.class,
                        environment.getProperty("models.thinking.enabled", Boolean.class, false)),
                observation, true, headerWait);
    }

    private static double resolveHeaderWaitSeconds(org.springframework.core.env.Environment environment,
            String role, String group, double defaultSeconds) {
        Double roleValue = environment.getProperty("models." + role + ".header-wait-seconds", Double.class);
        Double groupValue = environment.getProperty("models." + group + ".header-wait-seconds", Double.class);
        double resolved = roleValue != null ? roleValue : (groupValue != null ? groupValue : defaultSeconds);
        if (!Double.isFinite(resolved) || resolved <= 0.0) {
            throw new WorkflowAgentHost.Failure("MODEL_CONFIGURATION_INVALID");
        }
        return resolved;
    }

    private static Supplier<Model> configured(String apiBase, String apiKey, String modelName,
            boolean enableThinking, UnaryOperator<Model> observation, boolean routing, double headerWaitSeconds) {
        WorkflowAgentHost.validateConfiguration(apiBase, apiKey, modelName);
        Objects.requireNonNull(observation, "observation");
        try {
            ModelRequestConfig.ModelRequestConfigBuilder request = ModelRequestConfig.builder().modelName(modelName);
            // Spring sends an explicit boolean, including false; omission delegates to provider defaults.
            request.extraFields(Map.of("enable_thinking", enableThinking));
            // Set connectTimeoutSeconds + streamIdleSeconds (core requires 300..900s) and per-tier header wait via timeout().
            var client = ModelClientConfig.builder().clientProvider("openai").apiBase(apiBase).apiKey(apiKey)
                    .connectTimeoutSeconds(DEFAULT_CONNECT_TIMEOUT_SECONDS)
                    .streamIdleSeconds(DEFAULT_STREAM_IDLE_SECONDS)
                    .timeout(headerWaitSeconds);
            // Routing owns its retry; product calls own a wall-clock budget. Neither permits hidden transport retries.
            if (routing) client.maxRetries(0);
            Model model = new Model(client.build(), request.build());
            return () -> {
                Model observed=Objects.requireNonNull(observation.apply(model), "observed model");
                // The Host's general model is used for TRANSFER/WEALTH understanding. Off preserves old retry policy.
                if(!routing&&observed instanceof ProviderStreamOptIn)model.getModelClientConfig().setMaxRetries(0);
                return observed;
            };
        } catch (RuntimeException invalid) {
            throw new WorkflowAgentHost.Failure("MODEL_CONFIGURATION_INVALID");
        }
    }
}
