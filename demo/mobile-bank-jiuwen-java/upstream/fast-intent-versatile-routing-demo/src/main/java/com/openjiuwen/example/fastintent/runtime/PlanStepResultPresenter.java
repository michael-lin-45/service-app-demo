/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.runtime;

import com.openjiuwen.harness.rails.TaskPlanningRail;
import com.openjiuwen.harness.tools.TodoItem;
import com.openjiuwen.harness.tools.TodoStatus;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Adds newly completed plan-step results to the next user-facing interrupt.
 */
final class PlanStepResultPresenter {
    private static final String INTERRUPT_KEY = "_interrupt";

    private final TaskPlanningRail taskPlanningRail;
    private final Map<String, Set<String>> displayedTaskIds = new ConcurrentHashMap<>();

    PlanStepResultPresenter(TaskPlanningRail taskPlanningRail) {
        this.taskPlanningRail = Objects.requireNonNull(taskPlanningRail, "taskPlanningRail");
    }

    QueryResponse decorate(String sessionId, QueryResponse response) {
        if (response == null || !(response.getResult() instanceof Map<?, ?> rawResult)
                || !(rawResult.get(INTERRUPT_KEY) instanceof Map<?, ?> rawInterrupt)) {
            return response;
        }
        Map<String, Object> interrupt = decorateInterrupt(sessionId, rawInterrupt);
        if (interrupt == rawInterrupt) {
            return response;
        }
        Map<String, Object> result = copy(rawResult);
        result.put(INTERRUPT_KEY, interrupt);
        result.put("content", interrupt.get("message"));
        response.setResult(result);
        return response;
    }

    QueryChunk decorate(String sessionId, QueryChunk chunk) {
        if (chunk == null || !QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())
                || !(chunk.getData() instanceof Map<?, ?> rawInterrupt)) {
            return chunk;
        }
        Map<String, Object> interrupt = decorateInterrupt(sessionId, rawInterrupt);
        return interrupt == rawInterrupt ? chunk : new QueryChunk(chunk.getType(), interrupt);
    }

    void clear(String sessionId) {
        if (sessionId != null) {
            displayedTaskIds.remove(sessionId);
        }
    }

    private Map<String, Object> decorateInterrupt(String sessionId, Map<?, ?> rawInterrupt) {
        if (sessionId == null || sessionId.isBlank()) {
            return sameMap(rawInterrupt);
        }
        List<TodoItem> todos = taskPlanningRail.cachedTodos(sessionId);
        if (todos.size() < 2 || todos.stream().noneMatch(PlanStepResultPresenter::isInProgress)) {
            return sameMap(rawInterrupt);
        }

        Set<String> displayed = displayedTaskIds.computeIfAbsent(sessionId, ignored -> ConcurrentHashMap.newKeySet());
        List<TodoItem> newlyCompleted = new ArrayList<>();
        synchronized (displayed) {
            for (TodoItem todo : todos) {
                if (todo != null && todo.isCompleted() && !displayed.contains(taskKey(todo))) {
                    newlyCompleted.add(todo);
                }
            }
            if (newlyCompleted.isEmpty()) {
                return sameMap(rawInterrupt);
            }
            newlyCompleted.forEach(todo -> displayed.add(taskKey(todo)));
        }

        String completed = completedMessage(todos, newlyCompleted);
        String nextPrompt = text(rawInterrupt.get("message"));
        String message = nextPrompt.isBlank() ? completed : completed + "\n\n接下来：" + nextPrompt;
        Map<String, Object> interrupt = copy(rawInterrupt);
        interrupt.put("message", message);
        return interrupt;
    }

    private static String completedMessage(List<TodoItem> todos, List<TodoItem> completed) {
        List<String> lines = new ArrayList<>();
        for (TodoItem todo : completed) {
            int index = todos.indexOf(todo) + 1;
            String summary = text(todo.getResultSummary());
            if (summary.isBlank()) {
                summary = text(todo.getContent());
            }
            lines.add("第 " + index + "/" + todos.size() + " 步已完成：" + sentence(summary));
        }
        return String.join("\n", lines);
    }

    private static boolean isInProgress(TodoItem todo) {
        return todo != null && todo.getStatus() == TodoStatus.IN_PROGRESS;
    }

    private static String taskKey(TodoItem todo) {
        String id = text(todo.getId());
        return id.isBlank() ? text(todo.getContent()) : id;
    }

    private static String sentence(String value) {
        if (value.isBlank() || "。！？.!?".indexOf(value.charAt(value.length() - 1)) >= 0) {
            return value;
        }
        return value + "。";
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sameMap(Map<?, ?> source) {
        return (Map<String, Object>) source;
    }

    private static Map<String, Object> copy(Map<?, ?> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }
}
