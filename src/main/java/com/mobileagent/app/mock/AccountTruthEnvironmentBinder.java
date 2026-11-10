package com.mobileagent.app.mock;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;
import org.springframework.stereotype.Component;

/**
 * 把 Spring {@link Environment} 里的账户库路径交给 {@link AccountTruthProvider}。
 *
 * <p>此前只读 {@code System.getProperty} / {@code System.getenv}，导致
 * {@code --workflow.bank.account.db=...}（Spring Boot 命令行参数，落在 {@code Environment}）
 * 不生效。现在三种来源都支持，优先级从高到低：</p>
 * <ol>
 *   <li>{@code commandLineArgs}：{@code --workflow.bank.account.db=<绝对路径>}</li>
 *   <li>{@code systemEnvironment}：{@code WORKFLOW_BANK_ACCOUNT_DB}</li>
 *   <li>{@code systemProperties}：{@code -Dworkflow.bank.account.db=<绝对路径>}</li>
 * </ol>
 *
 * <p>三路都为空时退回 {@link AccountTruthProvider} 的开发期自动发现
 * （回执标记 {@code AUTO_DISCOVERED}，不得用于正式双栈）。配置了但文件不存在时按 {@code NONE}
 * 处理，不回落自动发现。</p>
 */
@Slf4j
@Component
public class AccountTruthEnvironmentBinder {

    public AccountTruthEnvironmentBinder(Environment environment) {
        String value = null;
        String origin = AccountTruthProvider.ORIGIN_NONE;
        if (environment instanceof ConfigurableEnvironment configurable) {
            value = read(configurable, "commandLineArgs", AccountTruthProvider.DB_PROPERTY);
            if (value != null) {
                origin = AccountTruthProvider.ORIGIN_COMMAND_LINE;
            } else {
                value = read(configurable, "systemEnvironment", AccountTruthProvider.DB_ENV);
                if (value != null) {
                    origin = AccountTruthProvider.ORIGIN_ENVIRONMENT_VARIABLE;
                } else {
                    value = read(configurable, "systemProperties", AccountTruthProvider.DB_PROPERTY);
                    if (value != null) {
                        origin = AccountTruthProvider.ORIGIN_SYSTEM_PROPERTY;
                    }
                }
            }
        }
        AccountTruthProvider.configure(value, origin);
        log.info("[AccountTruth] Spring Environment binding: origin={} value={}",
                origin, value == null ? "-" : value);
    }

    /** 只在指定 property source 内取原始值，避免 Environment 的隐式优先级把来源混在一起。 */
    private static String read(ConfigurableEnvironment environment, String propertySourceName, String key) {
        PropertySource<?> source = environment.getPropertySources().get(propertySourceName);
        if (source == null || !source.containsProperty(key)) {
            return null;
        }
        Object value = source.getProperty(key);
        if (value == null) {
            return null;
        }
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }
}
