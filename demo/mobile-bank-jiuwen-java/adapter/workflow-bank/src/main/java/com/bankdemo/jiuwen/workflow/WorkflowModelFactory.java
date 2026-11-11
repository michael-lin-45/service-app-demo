package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/** The existing real provider factory, with an optional observation applied when the request obtains its model. */
final class WorkflowModelFactory {
    private WorkflowModelFactory() {
    }

    static Supplier<Model> configured(String apiBase, String apiKey, String modelName,
            UnaryOperator<Model> observation) {
        WorkflowAgentHost.validateConfiguration(apiBase, apiKey, modelName);
        Objects.requireNonNull(observation, "observation");
        try {
            Model model = new Model(ModelClientConfig.builder().clientProvider("openai").apiBase(apiBase)
                    .apiKey(apiKey).timeout(30.0).build(), ModelRequestConfig.builder().modelName(modelName).build());
            return () -> Objects.requireNonNull(observation.apply(model), "observed model");
        } catch (RuntimeException invalid) {
            throw new WorkflowAgentHost.Failure("MODEL_CONFIGURATION_INVALID");
        }
    }
}
