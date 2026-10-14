/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.balance.runtime;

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
 * DeepAgent runtime for balance queries.
 *
 * @since 0.1.0
 */
@SpringBootApplication
@EnableConfigurationProperties(BankDemoRuntimeProperties.class)
@Import(A2aSecurityObservationConfig.class)
public class BalanceAgentApplication {
    public static void main(String[] args) {
        SpringApplication.run(BalanceAgentApplication.class, args);
    }

    @Bean
    AgentHandler balanceAgentHandler(BankDemoRuntimeProperties properties) {
        BankAgentDefinition definition = new BankAgentDefinition("balance-agent", "BalanceAgent",
                "Handles account balance queries", "你是余额查询专员。收到请求后调用 query_balance，并用简洁中文返回余额、币种和账户。",
                "target/balance-agent-workspace", false);
        return new JiuwenCoreAgentHandler(
                BankDemoAgentFactory.create(definition, List.of(BankTools.balance()), List.of(),
                        properties.toRuntimeOptions()));
    }
}
