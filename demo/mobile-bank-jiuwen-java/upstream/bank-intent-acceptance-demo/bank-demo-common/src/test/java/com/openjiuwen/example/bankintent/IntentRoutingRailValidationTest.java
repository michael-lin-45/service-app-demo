/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agents.intent.api.IntentSuite;
import com.openjiuwen.agents.intent.deepagent.IntentRoutingRail;
import com.openjiuwen.agents.intent.initializer.DefaultIntentInitializer;
import com.openjiuwen.agents.intent.model.CustomIntentRegistration;
import com.openjiuwen.agents.intent.model.IntentCatalogInput;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.agents.intent.model.InvokeToolAction;
import com.openjiuwen.agents.intent.model.ReturnAction;
import com.openjiuwen.agents.intent.spi.IntentResultFunction;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * FEAT-020 {@code IntentRoutingRail} 输入解析非法分支补充测试（单元测试，落在 bank-demo-common）。
 *
 * <p>对应测试计划 §9.3 新增的 S-P1~S-P3。钉住 rail 层对非法 Tool 入参的拒绝：非法 JSON、非 Map 非
 * String、以及 InvokeToolAction 缺失 ToolCall 时均应写 FAILED 结果，不泄漏异常。
 */
class IntentRoutingRailValidationTest {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Test
    void rejectsMalformedJsonToolArgs() throws Exception {
        IntentRoutingRail rail = new IntentRoutingRail(suiteReturning(context -> new ReturnAction("ok")));
        ToolCall toolCall = ToolCall.builder().id("call-1").name(IntentRoutingRail.TOOL_NAME)
                .arguments("not-json").build();
        ToolCallInputs inputs = ToolCallInputs.builder().toolCall(toolCall).toolName(toolCall.getName())
                .toolArgs(toolCall.getArguments()).build();

        rail.beforeToolCall(AgentCallbackContext.builder().inputs(inputs).extra(new LinkedHashMap<>()).build());

        assertThat(json(inputs)).containsEntry("status", "FAILED")
                .containsEntry("message", "intent call inputs are invalid");
    }

    @Test
    void rejectsNonMapNonStringToolArgs() throws Exception {
        IntentRoutingRail rail = new IntentRoutingRail(suiteReturning(context -> new ReturnAction("ok")));
        ToolCallInputs inputs = ToolCallInputs.builder().toolName(IntentRoutingRail.TOOL_NAME).toolArgs(123).build();

        rail.beforeToolCall(AgentCallbackContext.builder().inputs(inputs).extra(new LinkedHashMap<>()).build());

        assertThat(json(inputs)).containsEntry("status", "FAILED")
                .containsEntry("message", "intent call inputs are invalid");
    }

    @Test
    void rejectsMissingToolCallOnInvokeAction() throws Exception {
        IntentRoutingRail rail = new IntentRoutingRail(
                suiteReturning(context -> new InvokeToolAction("a2a_delegate", Map.of("agentName", "transfer"))));
        ToolCallInputs inputs = ToolCallInputs.builder().toolName(IntentRoutingRail.TOOL_NAME)
                .toolArgs("{\"semantic\":\"x\"}").build();

        rail.beforeToolCall(AgentCallbackContext.builder().inputs(inputs).extra(new LinkedHashMap<>()).build());

        assertThat(json(inputs)).containsEntry("status", "FAILED")
                .containsEntry("message", "intent call has no ToolCall");
    }

    private static IntentSuite suiteReturning(IntentResultFunction resultFunction) {
        IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.defaults())
                .initializer(new DefaultIntentInitializer())
                .matcher(context -> List
                        .of(context.catalogSnapshot().initializedIntents().matchableIntents().get(0)))
                .build();
        suite.replaceCatalog(new IntentCatalogInput(List.of(),
                List.of(new CustomIntentRegistration("intent", "intent description", resultFunction)), null));
        return suite;
    }

    private static Map<String, Object> json(ToolCallInputs inputs) throws Exception {
        return OBJECT_MAPPER.readValue(inputs.getToolMsg().getContentAsString(), new TypeReference<>() {
        });
    }
}
