/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.runtime;

import com.openjiuwen.service.spec.security.AuthorizationResult;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Registers the downstream A2A auth-header observation filter on every business agent runtime,
 * and the FEAT-043 B-族 deny-all authorizer (test-only) when {@code auth.enabled=true}.
 *
 * <p>Downstream runtimes import this configuration explicitly (they do not component-scan the
 * shared {@code runtime} package). The filter is bound to the A2A JSON-RPC endpoint only. The
 * deny-all authorizer is off by default and only activates under the {@code feat043-auth} profile,
 * leaving the existing plaintext / feat043 links untouched.
 *
 * @since 0.1.2
 */
@Configuration
public class A2aSecurityObservationConfig {
    @Bean
    FilterRegistrationBean<A2aAuthObservationFilter> a2aAuthObservationFilter() {
        FilterRegistrationBean<A2aAuthObservationFilter> registration =
                new FilterRegistrationBean<>(new A2aAuthObservationFilter());
        registration.addUrlPatterns("/a2a", "/a2a/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    /**
     * FEAT-043 B 族复验：{@code auth.enabled=true} 时提供一个拒绝所有资源/动作的授权器，
     * 触发下游入站 403。默认不注册，不影响现有链路。
     *
     * @return 拒绝所有资源/动作的授权器
     */
    @Bean
    @ConditionalOnProperty(prefix = "openjiuwen.service.security.auth", name = "enabled", havingValue = "true")
    FineGrainedAuthorizer denyAllAuthorizer() {
        return request -> AuthorizationResult.deny("deny-all test policy (FEAT-043 B)");
    }
}
