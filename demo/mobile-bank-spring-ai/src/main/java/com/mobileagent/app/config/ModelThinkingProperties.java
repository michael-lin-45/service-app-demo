package com.mobileagent.app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 模型 thinking 开关（按模型角色可配置）。
 *
 * <p>默认关闭：{@code models.thinking.enabled} 缺省为 false，保持既有全局行为；
 * 只有显式列在 {@code models.thinking.roles.<role>} 的业务角色才会向供应商发送
 * {@code enable_thinking=true}。角色与 {@code ModelConfig} 中各 ChatModel bean 一一对应。</p>
 *
 * <p>注意：开启 thinking 只改变请求参数，不等于能读到思维链；原生 reasoning 仍为
 * NOT_PROVEN / WAITING_SOURCE。</p>
 */
@Component
@ConfigurationProperties(prefix = "models.thinking")
public class ModelThinkingProperties {

    /** 默认值：关闭。 */
    private boolean enabled = false;

    /** 按角色覆盖；键为角色名（如 wealth-interpret / orch-planner / orch）。 */
    private Map<String, Boolean> roles = new LinkedHashMap<>();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Map<String, Boolean> getRoles() {
        return roles;
    }

    public void setRoles(Map<String, Boolean> roles) {
        this.roles = roles;
    }

    /** 某角色的生效值：角色显式配置优先，否则落到全局默认。 */
    public boolean thinkingEnabledFor(String role) {
        if (role == null) {
            return enabled;
        }
        Boolean scoped = roles.get(role);
        return scoped != null ? scoped : enabled;
    }
}
