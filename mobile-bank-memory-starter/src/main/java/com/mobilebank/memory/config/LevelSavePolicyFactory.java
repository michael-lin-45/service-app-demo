package com.mobilebank.memory.config;

import com.mobilebank.memory.config.MemoryProperties.LevelPolicyConfig;
import com.mobilebank.memory.message.MessageType;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class LevelSavePolicyFactory {

    private LevelSavePolicyFactory() {}

    public static LevelSavePolicy createPolicy(LevelPolicyConfig config) {
        if (config == null) { return LevelSavePolicy.hotForUserAndAgent(); }
        String strategy = config.getStrategy();
        if (strategy == null || strategy.trim().isEmpty()) { return LevelSavePolicy.hotForUserAndAgent(); }
        String strategyUpper = strategy.toUpperCase();

        if ("HOT_FOR_SPECIFIC_TYPES".equals(strategyUpper)) {
            Set<MessageType> hotTypes = parseMessageTypes(config.getHotTypes());
            Set<MessageType> coldTypes = parseMessageTypes(config.getColdTypes());
            return LevelSavePolicy.hotForSpecificTypes(hotTypes, coldTypes);
        }
        if ("HOT_ONLY".equals(strategyUpper)) {
            Set<MessageType> hotTypes = parseMessageTypes(config.getHotTypes());
            return LevelSavePolicy.hotOnly(hotTypes);
        }
        if ("COLD_ONLY".equals(strategyUpper)) { return LevelSavePolicy.coldOnly(); }
        if ("HOT_AND_COLD".equals(strategyUpper)) { return LevelSavePolicy.hotAndCold(); }
        return LevelSavePolicy.hotForUserAndAgent();
    }

    public static Map<String, LevelSavePolicy> createPolicies(MemoryProperties properties) {
        Map<String, LevelSavePolicy> policies = new LinkedHashMap<>();
        Map<String, LevelPolicyConfig> levelPoliciesConfig = properties.getLevelPolicies();
        if (levelPoliciesConfig != null) {
            for (Map.Entry<String, LevelPolicyConfig> entry : levelPoliciesConfig.entrySet()) {
                policies.put(entry.getKey(), createPolicy(entry.getValue()));
            }
        }
        return policies;
    }

    private static Set<MessageType> parseMessageTypes(List<String> typeNames) {
        if (typeNames == null || typeNames.isEmpty()) { return null; }
        Set<MessageType> types = EnumSet.noneOf(MessageType.class);
        for (String name : typeNames) {
            if (name == null || name.trim().isEmpty()) { continue; }
            try {
                MessageType mt = MessageType.valueOf(name.trim().toUpperCase());
                types.add(mt);
            } catch (IllegalArgumentException e) {
                boolean found = false;
                for (MessageType mt : MessageType.values()) {
                    if (mt.getValue().equalsIgnoreCase(name.trim())) {
                        types.add(mt);
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    throw new IllegalArgumentException("Unknown message type: " + name
                            + ". Supported types: " + java.util.Arrays.toString(MessageType.values()));
                }
            }
        }
        return types;
    }
}
