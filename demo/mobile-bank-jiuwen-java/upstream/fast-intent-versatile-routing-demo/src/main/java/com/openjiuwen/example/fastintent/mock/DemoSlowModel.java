/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.mock;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.output_parsers.BaseOutputParser;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deterministic local model fixture. Its counter measures entry into the slow model.
 *
 * @since 0.1.1
 */
public final class DemoSlowModel extends Model {
    private final AtomicInteger calls = new AtomicInteger();

    public DemoSlowModel() {
        super(ModelClientConfig.builder().clientProvider("OpenAI").apiKey("demo-unused").apiBase("http://127.0.0.1:1")
                .build(), ModelRequestConfig.builder().modelName("demo").build());
    }

    /**
     * Returns the number of mock model invocations.
     *
     * @return number of recognizer or mock model invocations
     */
    public int calls() {
        return calls.get();
    }

    @Override
    public AssistantMessage invoke(Object messages, Object tools, Float temperature, Float topP, String model,
            Integer maxTokens, String stop, BaseOutputParser parser, Float timeout, Map<String, Object> kwargs) {
        calls.incrementAndGet();
        if (messages instanceof List<?> list && !list.isEmpty()) {
            Object last = list.get(list.size() - 1);
            if (last instanceof UserMessage user && user.getContentAsString().contains("慢路匹配")) {
                try {
                    String args = new com.fasterxml.jackson.databind.ObjectMapper()
                            .writeValueAsString(Map.of("semantic", user.getContentAsString()));
                    return AssistantMessage.builder().role("assistant").content("")
                            .toolCalls(List.of(ToolCall.builder().id("slow:" + UUID.randomUUID()).name("intent_match")
                                    .arguments(args).type("function").build()))
                            .finishReason("tool_calls").build();
                } catch (java.io.IOException exception) {
                    throw new IllegalStateException(exception);
                }
            }
            if (last instanceof ToolMessage tool) {
                return AssistantMessage.builder().role("assistant").content("慢意图路径：" + tool.getContentAsString())
                        .finishReason("stop").build();
            }
        }
        return AssistantMessage.builder().role("assistant").content("慢意图路径：请进一步说明需要处理的任务。").finishReason("stop")
                .build();
    }

    @Override
    public Iterator<AssistantMessageChunk> stream(Object messages, Object tools, Float temperature, Float topP,
            String model, Integer maxTokens, String stop, BaseOutputParser parser, Float timeout,
            Map<String, Object> kwargs) {
        AssistantMessage result = invoke(messages, tools, temperature, topP, model, maxTokens, stop, parser, timeout,
                kwargs);
        return List.of(AssistantMessageChunk.builder().role("assistant").content(result.getContent())
                .toolCalls(result.getToolCalls()).finishReason(result.getFinishReason()).build()).iterator();
    }
}
