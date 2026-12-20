package com.mobileagent.app.orchestration.model;

import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.data.SubGraphProperties.SubGraphConfigProps;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

@Slf4j
@Component
public class StepTypeResolver {
    private final Map<String, StepType> cache;

    public StepTypeResolver(SubGraphProperties routingProps) {
        this.cache = new LinkedHashMap<>();
        for (SubGraphConfigProps intent : routingProps.getIntents()) {
            if (intent.getName() != null && intent.getIntentType() != null) {
                StepType type = "SKILL".equals(intent.getIntentType()) ? StepType.SKILL : StepType.L2;
                cache.put(intent.getName(), type);
            }
        }
        log.info("[StepTypeResolver] Initialized with {} intent→StepType mappings", cache.size());
    }

    public StepType resolve(String intent) {
        if (intent == null) return StepType.L2; // default
        StepType type = cache.get(intent);
        return type != null ? type : StepType.L2; // default to L2
    }
}
