/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.intent.runtime;

import com.openjiuwen.agents.intent.spi.IntentResultFunction;
import com.openjiuwen.core.retrieval.reranker.Reranker;
import com.openjiuwen.core.retrieval.reranker.StandardReranker;
import com.openjiuwen.example.bankintent.agent.BankAgentDefinition;
import com.openjiuwen.example.bankintent.agent.BankDemoAgentFactory;
import com.openjiuwen.example.bankintent.agent.BankIntentFunctions;
import com.openjiuwen.example.bankintent.agent.BankPlanProgressRail;
import com.openjiuwen.example.bankintent.agent.BankToolAuditRail;
import com.openjiuwen.example.bankintent.agent.BankTools;
import com.openjiuwen.example.bankintent.agent.IntentOnlyToolVisibilityRail;
import com.openjiuwen.example.bankintent.runtime.BankDemoRuntimeProperties;
import com.openjiuwen.harness.rails.TaskPlanningRail;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.security.AuthMaterial;
import com.openjiuwen.service.spec.security.ExternalAuthenticationException;
import com.openjiuwen.service.spec.security.ExternalAuthenticator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;

import java.util.List;
import java.util.Map;

/**
 * Entry runtime that routes every bank request through the intent suite.
 *
 * @since 0.1.0
 */
@SpringBootApplication
@EnableConfigurationProperties(BankDemoRuntimeProperties.class)
public class IntentAgentApplication {
    private static final String WORKSPACE = "target/intent-agent-workspace";
    private static final Logger AUTH_LOG = LoggerFactory.getLogger(IntentAgentApplication.class);

    public static void main(String[] args) {
        SpringApplication.run(IntentAgentApplication.class, args);
    }

    @Bean
    AgentHandler intentAgentHandler(BankDemoRuntimeProperties properties) {
        TaskPlanningRail taskPlanningRail = new TaskPlanningRail();
        BankAgentDefinition definition = new BankAgentDefinition("intent-bank-router", "IntentBankRouter",
                "Routes bank and local utility requests", """
                        你是银行业务统一入口。单一业务目标必须先交给 intent_match，不能自行选择业务工具。
                        所有用户请求（包括银行范围外、计算、日期和天气请求）都必须进入意图路由，不能直接回答。
                        单一业务目标先调用 intent_match；包含多个业务目标的请求必须先调用 todo_create 创建计划，且不得在计划创建前调用
                        intent_match；随后按计划为每个单一目标分别调用 intent_match，完成后汇总结果。
                        intent_match 会在同一次调用中完成远端 Agent 或本地工具执行，直接依据其结果回答。
                        当结果 status 为 INTENT_CHANGED 且包含 latestSemantic 时，必须使用 latestSemantic 再次调用
                        intent_match，不能结束本轮会话。
                        """, WORKSPACE, true);
        var handler = new JiuwenCoreAgentExtHandler(BankDemoAgentFactory.create(definition,
                List.of(BankTools.calculator(), BankTools.currentDate(), BankTools.weather()),
                List.of(new BankToolAuditRail(), new IntentOnlyToolVisibilityRail(), taskPlanningRail,
                        new BankPlanProgressRail(taskPlanningRail)),
                properties.toRuntimeOptions()));
        // 直接入口 ExtHandler 的策略接线：不依赖自动配置装饰（RV31-06），
        // 从部署属性注入 businessTerminalEnabled，确保确认/失败路径 Tool Span 可标 ERROR。
        handler.setObservationProfile(new com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.ObservationProfile(
                properties.getBusinessTerminalEnabled()));
        return handler;
    }

    @Bean
    Reranker intentReranker(BankDemoRuntimeProperties properties) {
        return new StandardReranker(properties.rerankerConfig(), properties.getReranker().getMaxRetries(), null, null);
    }

    @Bean("calculatorIntentResult")
    IntentResultFunction calculatorIntentResult() {
        return BankIntentFunctions.invokeWithQuery(BankTools.CALCULATOR);
    }

    @Bean("dateIntentResult")
    IntentResultFunction dateIntentResult() {
        return BankIntentFunctions.currentDate();
    }

    @Bean("weatherIntentResult")
    IntentResultFunction weatherIntentResult() {
        return BankIntentFunctions.invokeWithQuery(BankTools.WEATHER);
    }

    @Bean("bankFallbackIntentResult")
    IntentResultFunction fallbackIntentResult(BankDemoRuntimeProperties properties) {
        String target = properties.getFallbackTarget();
        if (target == null || target.isBlank()) {
            return BankIntentFunctions.fallback();
        }
        return BankIntentFunctions.remoteFallback(target);
    }

    @Bean
    @ConditionalOnProperty(name = "bank.demo.a2a-auth.enabled", havingValue = "true", matchIfMissing = true)
    ExternalAuthenticator a2aExternalAuthenticator(
            @Value("${BANK_DEMO_A2A_TOKEN:a2a-demo-token}") String token) {
        return (target, authConfig) -> {
            // env 开关仅用于 FEAT-043 负向复验（C5 抛异常 / C6 返回 queryParams）；未设置等价正常 Bearer。
            String mode = System.getenv("BANK_DEMO_AUTH_MODE");
            AUTH_LOG.info("A2A_AUTH_SPI target.url={} adapterType={} mode={}",
                    target == null ? "<null>" : target.url(),
                    target == null ? "<null>" : target.adapterType(),
                    mode == null ? "normal" : mode);
            if ("fail".equals(mode)) {
                throw new ExternalAuthenticationException("injected authentication failure (FEAT-043 C5)");
            }
            if ("query".equals(mode)) {
                return new AuthMaterial(Map.of(), Map.of("X-Demo-Api-Key", token), Map.of());
            }
            return new AuthMaterial(
                    Map.of("Authorization", "Bearer " + token), Map.of(), Map.of());
        };
    }
}
