package com.mobileagent.app.orchestration;

import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Resolves domain → outputKey mapping from yml config.
 *
 * <p>Derived from {@code orchestration.agents[].domain + .outputKey},
 * this is the single source of truth for domain-to-outputKey resolution
 * across the orchestration layer.
 *
 * <p>Extracted from OrchestrationCondition to eliminate the duplicated
 * mapping construction that would otherwise be needed by multiple components.
 */
@Slf4j
@Component
public class DomainOutputKeyResolver {

    private final Map<String, String> domainToOutputKey;

    public DomainOutputKeyResolver(OrchestrationProperties orchestrationProperties) {
        Map<String, String> mapping = new LinkedHashMap<>();
        for (OrchestrationProperties.AgentDefinition def : orchestrationProperties.getAgents()) {
            if (def.getDomain() != null && def.getOutputKey() != null) {
                mapping.put(def.getDomain(), def.getOutputKey());
            }
        }
        this.domainToOutputKey = Map.copyOf(mapping);
        log.info("[DomainOutputKeyResolver] Domain→OutputKey mapping: {}", domainToOutputKey);
    }

    /**
     * Get the outputKey for a domain.
     *
     * @param domain the domain name (e.g., "TRANSFER", "BILL")
     * @return the outputKey (e.g., "transfer_result"), or null if not mapped
     */
    public String getOutputKey(String domain) {
        return domainToOutputKey.get(domain);
    }
}
