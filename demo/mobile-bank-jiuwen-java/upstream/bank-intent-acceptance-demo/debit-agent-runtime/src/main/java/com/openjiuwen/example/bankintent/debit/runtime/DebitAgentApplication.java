/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.debit.runtime;

import com.openjiuwen.example.bankintent.agent.BankAgentDefinition;
import com.openjiuwen.example.bankintent.agent.BankDemoAgentFactory;
import com.openjiuwen.example.bankintent.agent.BankTools;
import com.openjiuwen.example.bankintent.runtime.A2aSecurityObservationConfig;
import com.openjiuwen.example.bankintent.runtime.BankDemoRuntimeProperties;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.util.List;

/**
 * DeepAgent runtime for debit-card replacement queries.
 *
 * @since 0.1.0
 */
@SpringBootApplication
@EnableConfigurationProperties(BankDemoRuntimeProperties.class)
@Import(A2aSecurityObservationConfig.class)
public class DebitAgentApplication {
    public static void main(String[] args) {
        SpringApplication.run(DebitAgentApplication.class, args);
    }

    @Bean
    AgentHandler debitAgentHandler(BankDemoRuntimeProperties properties) {
        BankAgentDefinition definition = new BankAgentDefinition("debit-agent", "DebitAgent",
                "Handles debit card replacement requests", "你是借记卡换卡专员。收到请求后调用 replace_debit_card，并用简洁中文返回换卡结果。",
                "target/debit-agent-workspace", false);
        return new JiuwenCoreAgentHandler(
                BankDemoAgentFactory.create(definition, List.of(BankTools.replaceDebitCard()), List.of(),
                        properties.toRuntimeOptions()));
    }
}
