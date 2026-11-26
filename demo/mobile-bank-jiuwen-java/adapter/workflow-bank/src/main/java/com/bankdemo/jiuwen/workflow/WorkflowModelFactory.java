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
    private WorkflowModelFactory() {
    }

    static Supplier<Model> configured(String apiBase, String apiKey, String modelName,
            UnaryOperator<Model> observation) {
        return configured(apiBase, apiKey, modelName, false, observation);
    }

    static Supplier<Model> configured(String apiBase, String apiKey, String modelName,
            boolean enableThinking, UnaryOperator<Model> observation) {
        return configured(apiBase, apiKey, modelName, enableThinking, observation, false);
    }

    static Supplier<Model> routing(org.springframework.core.env.Environment environment, String role,
            String fallbackBase, String fallbackKey, String fallbackModel, UnaryOperator<Model> observation) {
        String prefix = "models." + role + ".";
        return configured(WorkflowAgentHost.normalizeApiBase(environment.getProperty(prefix + "base-url", fallbackBase)),
                environment.getProperty(prefix + "api-key", fallbackKey),
                environment.getProperty(prefix + "model", fallbackModel),
                environment.getProperty("models.thinking.roles." + role, Boolean.class,
                        environment.getProperty("models.thinking.enabled", Boolean.class, false)), observation, true);
    }

    static Supplier<Model> productRole(org.springframework.core.env.Environment environment, String role,
            String fallbackBase, String fallbackKey, String fallbackModel, UnaryOperator<Model> observation) {
        if (!java.util.Set.of("param-extract", "wealth-interpret").contains(role))
            throw new IllegalArgumentException("PRODUCT_MODEL_ROLE_REQUIRED");
        String prefix = "models." + role + ".";
        return configured(WorkflowAgentHost.normalizeApiBase(environment.getProperty(prefix + "base-url", fallbackBase)),
                environment.getProperty(prefix + "api-key", fallbackKey),
                environment.getProperty(prefix + "model", fallbackModel),
                environment.getProperty("models.thinking.roles." + role, Boolean.class,
                        environment.getProperty("models.thinking.enabled", Boolean.class, false)), observation, true);
    }

    private static Supplier<Model> configured(String apiBase, String apiKey, String modelName,
            boolean enableThinking, UnaryOperator<Model> observation, boolean routing) {
        WorkflowAgentHost.validateConfiguration(apiBase, apiKey, modelName);
        Objects.requireNonNull(observation, "observation");
        try {
            ModelRequestConfig.ModelRequestConfigBuilder request = ModelRequestConfig.builder().modelName(modelName);
            // Spring sends an explicit boolean, including false; omission delegates to provider defaults.
            request.extraFields(Map.of("enable_thinking", enableThinking));
            var client = ModelClientConfig.builder().clientProvider("openai").apiBase(apiBase).apiKey(apiKey).timeout(30.0);
            // Routing owns its retry; product calls own a wall-clock budget. Neither permits hidden transport retries.
            if (routing) client.maxRetries(0);
            Model model = new Model(client.build(), request.build());
            return () -> Objects.requireNonNull(observation.apply(model), "observed model");
        } catch (RuntimeException invalid) {
            throw new WorkflowAgentHost.Failure("MODEL_CONFIGURATION_INVALID");
        }
    }
}
