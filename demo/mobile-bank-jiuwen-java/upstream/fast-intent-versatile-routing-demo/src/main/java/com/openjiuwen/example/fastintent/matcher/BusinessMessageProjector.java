/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.matcher;

import com.openjiuwen.agents.intent.model.IntentMessageSnapshot;
import com.openjiuwen.agents.intent.model.ProjectedMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * Allowlisted business text only; never tools, prompts, credentials or metadata.
 *
 * @since 0.1.1
 */
public record BusinessMessageProjector(int maxMessages, int maxChars) {
    public BusinessMessageProjector {
        if (maxMessages < 0 || maxChars < 1) {
            throw new IllegalArgumentException("Invalid projection limits");
        }
    }

    /**
     * Projects bounded user and assistant business text from the conversation history.
     *
     * @param history conversation snapshots to project
     * @return bounded business messages without tool or control messages
     */
    public List<ProjectedMessage> project(List<IntentMessageSnapshot> history) {
        List<ProjectedMessage> result = new ArrayList<>();
        for (IntentMessageSnapshot message : history) {
            if (!("user".equals(message.role()) || "assistant".equals(message.role())) || !message.toolCalls().isEmpty()
                    || !(message.contentSnapshot() instanceof String text) || text.isBlank()) {
                continue;
            }
            result.add(new ProjectedMessage(message.role(),
                    text.substring(0, Math.min(maxChars, text.length()))));
        }
        return List.copyOf(result.subList(Math.max(0, result.size() - maxMessages), result.size()));
    }
}
