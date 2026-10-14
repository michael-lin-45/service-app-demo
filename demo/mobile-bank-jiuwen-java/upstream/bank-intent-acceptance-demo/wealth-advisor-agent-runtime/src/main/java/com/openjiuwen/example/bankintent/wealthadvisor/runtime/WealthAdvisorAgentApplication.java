/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.wealthadvisor.runtime;

import com.openjiuwen.example.bankintent.agent.BankAgentDefinition;
import com.openjiuwen.example.bankintent.agent.BankDemoAgentFactory;
import com.openjiuwen.example.bankintent.agent.BankTools;
import com.openjiuwen.example.bankintent.runtime.BankDemoRuntimeProperties;
import com.openjiuwen.example.bankintent.runtime.A2aSecurityObservationConfig;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.util.List;

/**
 * DeepAgent runtime for wealth product recommendations.
 *
 * @since 0.1.0
 */
@SpringBootApplication
@EnableConfigurationProperties(BankDemoRuntimeProperties.class)
@Import(A2aSecurityObservationConfig.class)
public class WealthAdvisorAgentApplication {
    public static void main(String[] args) {
        SpringApplication.run(WealthAdvisorAgentApplication.class, args);
    }

    @Bean
    AgentHandler wealthAdvisorAgentHandler(BankDemoRuntimeProperties properties) {
        BankAgentDefinition definition = new BankAgentDefinition("wealth-advisor-agent", "WealthAdvisorAgent",
                "Recommends wealth products", "你是理财推荐专员。调用 recommend_wealth 分析完整请求，并返回产品、风险等级和参考收益率。",
                "target/wealth-advisor-agent-workspace", false);
        return new JiuwenCoreAgentHandler(BankDemoAgentFactory.create(definition,
                List.of(BankTools.wealthRecommendation()), List.of(), properties.toRuntimeOptions()));
    }
}
