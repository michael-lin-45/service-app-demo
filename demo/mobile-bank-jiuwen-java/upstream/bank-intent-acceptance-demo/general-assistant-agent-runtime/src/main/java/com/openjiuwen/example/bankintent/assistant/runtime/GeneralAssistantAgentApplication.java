/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.assistant.runtime;

import com.openjiuwen.example.bankintent.agent.BankAgentDefinition;
import com.openjiuwen.example.bankintent.agent.BankDemoAgentFactory;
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
 * DeepAgent runtime for generalized fallback assistance.
 *
 * <p>这个 Agent 只作为 FEAT-020 fallback 绑定远端 Agent 的委托目标：其 Agent Card
 * <b>不声明任何 business Skill</b>，因此不会进入意图匹配候选集合；仅当其被 fallback
 * 结果函数以 {@code a2a_delegate(agentName=general-assistant-agent)} 委托时才被调用，
 * 收到 {@code remoteInput} 后用底层 LLM 直接回答。
 *
 * @since 0.1.0
 */
@SpringBootApplication
@EnableConfigurationProperties(BankDemoRuntimeProperties.class)
@Import(A2aSecurityObservationConfig.class)
public class GeneralAssistantAgentApplication {
    public static void main(String[] args) {
        SpringApplication.run(GeneralAssistantAgentApplication.class, args);
    }

    @Bean
    AgentHandler generalAssistantAgentHandler(BankDemoRuntimeProperties properties) {
        BankAgentDefinition definition = new BankAgentDefinition("general-assistant-agent", "GeneralAssistant",
                "通用兜底问答，处理未匹配到任何银行或本地能力的请求",
                "你是通用助手。用户请求未匹配到任何银行业务或本地能力时，直接、简洁地回答用户问题，不要调用任何业务工具。",
                "target/general-assistant-workspace", false);
        return new JiuwenCoreAgentHandler(
                BankDemoAgentFactory.create(definition, List.of(), List.of(), properties.toRuntimeOptions()));
    }
}