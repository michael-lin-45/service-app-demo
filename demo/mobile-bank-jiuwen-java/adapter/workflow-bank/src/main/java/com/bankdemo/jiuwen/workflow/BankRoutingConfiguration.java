package com.bankdemo.jiuwen.workflow;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

/** Reads the same bank routing registry used by the Spring application. */
final class BankRoutingConfiguration {
    record DomainRegistration(String description, List<String> keywords) { }
    record IntentRegistration(String name, String domain, String graphBean, String intentType, String description, String scope,
            List<String> providesFields, List<String> unavailableFields) { }
    final Map<String, Set<String>> keywords;
    final Map<String, Set<String>> intents;
    final Map<String, String> intentDescriptions;
    private BankRoutingConfiguration(Map<String, Set<String>> keywords, Map<String, Set<String>> intents,
            Map<String, String> intentDescriptions) {
        this.keywords = keywords;
        this.intents = intents;
        this.intentDescriptions = Map.copyOf(intentDescriptions);
    }
    static BankRoutingConfiguration from(Environment environment) {
        var binder = Binder.get(environment);
        var domains = binder.bind("routing.domains", Bindable.mapOf(String.class, DomainRegistration.class))
                .orElseThrow(() -> new IllegalStateException("BANK_ROUTING_DOMAINS_MISSING"));
        var registrations = binder.bind("routing.intents", Bindable.listOf(IntentRegistration.class))
                .orElseThrow(() -> new IllegalStateException("BANK_ROUTING_INTENTS_MISSING"));
        Map<String, Set<String>> keywords = new LinkedHashMap<>();
        domains.forEach((name, value) -> keywords.put(name, value.keywords() == null ? Set.of() : Set.copyOf(value.keywords())));
        Map<String, Set<String>> intents = new LinkedHashMap<>();
        Map<String, String> descriptions = new LinkedHashMap<>();
        registrations.forEach(value -> {
            if (value.name() == null || value.domain() == null) throw new IllegalStateException("BANK_ROUTING_REGISTRATION_INVALID");
            // Spring SubGraphRegistry.init registers only graph-backed L2 entries; Skill-only entries belong to orchestration.
            if (value.graphBean() == null || value.graphBean().isBlank()) return;
            intents.computeIfAbsent(value.domain(), ignored -> new java.util.LinkedHashSet<>()).add(value.name());
            descriptions.put(value.name(), "[" + value.intentType() + "] " + String.valueOf(value.description())
                    + "；处理边界：" + String.valueOf(value.scope())
                    + "；提供字段：" + String.valueOf(value.providesFields())
                    + "；不提供字段：" + String.valueOf(value.unavailableFields()));
        });
        intents.putIfAbsent("CHAT", Set.of("CHAT"));
        intents.putIfAbsent("UNSUPPORTED", Set.of("UNSUPPORTED"));
        intents.putIfAbsent("ORCHESTRATION", Set.of("ORCHESTRATION"));
        return new BankRoutingConfiguration(keywords, intents, descriptions);
    }
}
