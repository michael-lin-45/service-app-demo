package com.mobileagent.app.config;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * thinking 开关默认值回归：默认必须为关，只有显式角色开启。
 * 防止后续改动把默认值翻成 true 而悄悄扩大范围。
 */
class ModelThinkingPropertiesTest {

    @Test
    void defaultsToDisabledForEveryRole() {
        ModelThinkingProperties properties = new ModelThinkingProperties();
        assertFalse(properties.isEnabled());
        assertFalse(properties.thinkingEnabledFor("wealth-interpret"));
        assertFalse(properties.thinkingEnabledFor("orch"));
        assertFalse(properties.thinkingEnabledFor(null));
    }

    @Test
    void roleOverrideWinsOverGlobalDefault() {
        ModelThinkingProperties properties = new ModelThinkingProperties();
        properties.setEnabled(false);
        properties.setRoles(Map.of(
                "wealth-interpret", true,
                "orch-planner", true,
                "orch", true,
                "chat", false,
                "domain", false));

        assertTrue(properties.thinkingEnabledFor("wealth-interpret"));
        assertTrue(properties.thinkingEnabledFor("orch-planner"));
        assertTrue(properties.thinkingEnabledFor("orch"));
        assertFalse(properties.thinkingEnabledFor("chat"));
        assertFalse(properties.thinkingEnabledFor("domain"));
    }
}
