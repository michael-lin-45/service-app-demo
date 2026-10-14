/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agents.intent.deepagent.IntentRoutingRail;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.example.handoff.mock.FastIntentMockWorkflows;
import com.openjiuwen.harness.rails.TaskPlanningRail;
import com.openjiuwen.harness.tools.TodoItem;
import com.openjiuwen.harness.tools.TodoStatus;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Keeps a planned intent call scoped to the single task currently being executed.
 *
 * @since 0.1.1
 */
public final class PlannedIntentSemanticRail extends AgentRail {
    /**
     * Runs before the generic IntentRoutingRail resolves the virtual Tool.
     */
    public static final int PRIORITY = IntentRoutingRail.PRIORITY + 10;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final TaskPlanningRail taskPlanningRail;

    public PlannedIntentSemanticRail(TaskPlanningRail taskPlanningRail) {
        this.taskPlanningRail = Objects.requireNonNull(taskPlanningRail, "taskPlanningRail");
    }

    @Override
    public int getPriority() {
        return PRIORITY;
    }

    @Override
    public void beforeToolCall(AgentCallbackContext context) {
        if (!(context.getInputs() instanceof ToolCallInputs inputs) || !isIntentCall(inputs)
                || context.getSession() == null || context.getSession().getSessionId() == null) {
            return;
        }
        List<TodoItem> active = taskPlanningRail.cachedTodos(context.getSession().getSessionId()).stream()
                .filter(Objects::nonNull).filter(todo -> todo.getStatus() == TodoStatus.IN_PROGRESS).toList();
        if (active.size() != 1) {
            return;
        }
        String taskSemantic = text(active.get(0).getContent());
        Set<String> taskIntents = FastIntentMockWorkflows.positiveIntents(taskSemantic);
        if (taskSemantic.isBlank() || taskIntents.size() != 1) {
            return;
        }
        Map<String, Object> arguments = arguments(inputs);
        String supplied = text(arguments.get("semantic"));
        if (FastIntentMockWorkflows.positiveIntents(supplied).equals(taskIntents)) {
            return;
        }
        arguments.put("semantic", taskSemantic);
        inputs.setToolArgs(arguments);
        ToolCall call = inputs.getToolCall();
        if (call != null) {
            try {
                call.setArguments(JSON.writeValueAsString(arguments));
            } catch (JsonProcessingException exception) {
                throw new IllegalStateException("Cannot scope planned intent semantic", exception);
            }
        }
    }

    private static boolean isIntentCall(ToolCallInputs inputs) {
        return IntentRoutingRail.TOOL_NAME.equals(inputs.getToolName())
                || inputs.getToolCall() != null && IntentRoutingRail.TOOL_NAME.equals(inputs.getToolCall().getName());
    }

    private static Map<String, Object> arguments(ToolCallInputs inputs) {
        Object value = inputs.getToolArgs();
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, item) -> result.put(String.valueOf(key), item));
            return result;
        }
        String json = value instanceof String text
                ? text
                : inputs.getToolCall() == null ? null : inputs.getToolCall().getArguments();
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return new LinkedHashMap<>(JSON.readValue(json, MAP_TYPE));
        } catch (JsonProcessingException exception) {
            return new LinkedHashMap<>();
        }
    }

    private static String text(Object value) {
        return value instanceof String text ? text.strip() : "";
    }
}
