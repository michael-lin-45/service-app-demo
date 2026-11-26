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
        WorkflowAgentHost.validateConfiguration(apiBase, apiKey, modelName);
        Objects.requireNonNull(observation, "observation");
        try {
            ModelRequestConfig.ModelRequestConfigBuilder request = ModelRequestConfig.builder().modelName(modelName);
            // Spring sends an explicit boolean, including false; omission delegates to provider defaults.
            request.extraFields(Map.of("enable_thinking", enableThinking));
            Model model = new Model(ModelClientConfig.builder().clientProvider("openai").apiBase(apiBase)
                    .apiKey(apiKey).timeout(30.0).build(), request.build());
            return () -> Objects.requireNonNull(observation.apply(model), "observed model");
        } catch (RuntimeException invalid) {
            throw new WorkflowAgentHost.Failure("MODEL_CONFIGURATION_INVALID");
        }
    }
}
