/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.Session;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.TaskPlanningRail;
import com.openjiuwen.harness.tools.TodoItem;
import com.openjiuwen.harness.tools.TodoStatus;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Tests that completed or pending task keywords cannot contaminate planned routing. */
class PlannedIntentSemanticRailTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void replacesMixedSemanticWithTheOnlyInProgressTask() throws Exception {
        TaskPlanningRail planning = planning(
                List.of(todo("balance", "查余额", TodoStatus.COMPLETED), todo("transfer", "转账", TodoStatus.IN_PROGRESS)));
        ToolCall call = ToolCall.builder().id("call-1").name("intent_match").arguments("{\"semantic\":\"余额已经查完，现在转账\"}")
                .build();
        ToolCallInputs inputs = ToolCallInputs.builder().toolName("intent_match").toolCall(call)
                .toolArgs(call.getArguments()).build();

        new PlannedIntentSemanticRail(planning).beforeToolCall(
                AgentCallbackContext.builder().inputs(inputs).session(new TestSession("session-1")).build());

        assertThat(inputs.getToolArgs()).isEqualTo(Map.of("semantic", "转账"));
        assertThat(JSON.readTree(call.getArguments()).path("semantic").asText()).isEqualTo("转账");
    }

    @Test
    void preservesAUsefulSemanticAlreadyScopedToTheCurrentTask() {
        TaskPlanningRail planning = planning(List.of(todo("transfer", "转账", TodoStatus.IN_PROGRESS)));
        String semantic = "向收款账号2468转账100元";
        ToolCall call = ToolCall.builder().id("call-1").name("intent_match")
                .arguments("{\"semantic\":\"" + semantic + "\"}").build();
        ToolCallInputs inputs = ToolCallInputs.builder().toolName("intent_match").toolCall(call)
                .toolArgs(call.getArguments()).build();

        new PlannedIntentSemanticRail(planning).beforeToolCall(
                AgentCallbackContext.builder().inputs(inputs).session(new TestSession("session-1")).build());

        assertThat(inputs.getToolArgs()).isEqualTo(call.getArguments());
    }

    private static TaskPlanningRail planning(List<TodoItem> todos) {
        return new TaskPlanningRail() {
            @Override
            public List<TodoItem> cachedTodos(String sessionId) {
                return todos;
            }
        };
    }

    private static TodoItem todo(String id, String content, TodoStatus status) {
        return TodoItem.builder().id(id).content(content).activeForm(content).description(content).status(status)
                .build();
    }

    private static final class TestSession implements Session {
        private final String id;
        private final Map<String, Object> state = new HashMap<>();

        private TestSession(String id) {
            this.id = id;
        }

        @Override
        public String getSessionId() {
            return id;
        }

        @Override
        public Object getState(String key) {
            return state.get(key);
        }

        @Override
        public void updateState(Map<String, Object> values) {
            state.putAll(values);
        }

        @Override
        public void writeStream(Object data) {
        }
    }
}
