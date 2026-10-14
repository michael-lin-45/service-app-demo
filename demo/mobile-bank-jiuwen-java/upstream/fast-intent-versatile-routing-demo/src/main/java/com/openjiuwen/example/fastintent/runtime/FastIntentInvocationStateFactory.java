/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.runtime;

import com.openjiuwen.agents.intent.fast.FastIntentCheckpoint;
import com.openjiuwen.agents.intent.fast.FastIntentInvocationKind;
import com.openjiuwen.agents.intent.fast.FastIntentInvocationState;
import com.openjiuwen.core.session.Session;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptionState;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/**
 * Rehydrates evidence from the existing Core checkpoint, never from conversation-id guesses.
 *
 * @since 0.1.1
 */
public final class FastIntentInvocationStateFactory {
    /**
     * Session environment key for trusted Runtime entry information.
     */
    public static final String ENTRY_KEY = "demo.fastIntent.entry";

    public record Entry(String query, Map<String, Object> remoteResults, boolean taskResume) {
        public Entry {
            remoteResults = Map.copyOf(remoteResults);
        }

        @Override
        public String toString() {
            return "FastIntentEntry[internal]";
        }
    }

    /**
     * Rehydrates invocation state from the session checkpoint and trusted remote results.
     *
     * @param entry trusted Runtime entry information
     * @param session session containing checkpoint and interruption state
     * @return rehydrated fast-intent invocation state
     */
    public FastIntentInvocationState create(Entry entry, Session session) {
        Object interruption = session.getState(ToolInterruptionState.INTERRUPTION_KEY);
        Object saved = session.getState(FastIntentInvocationState.CHECKPOINT_KEY);
        FastIntentCheckpoint checkpoint = saved instanceof FastIntentCheckpoint value
                && matches(interruption, value.toolCallId()) ? value : FastIntentCheckpoint.empty();
        FastIntentInvocationKind kind = !entry.remoteResults().isEmpty()
                ? FastIntentInvocationKind.REMOTE_RESULT_RESUME
                : interruption instanceof ToolInterruptionState || entry.taskResume()
                        ? FastIntentInvocationKind.TASK_RESUME
                        : FastIntentInvocationKind.NEW_REQUEST;
        FastIntentInvocationState state = new FastIntentInvocationState(kind, entry.query(), checkpoint);
        Object result = entry.remoteResults().get(checkpoint.toolCallId());
        if (state.owns(checkpoint.toolCallId()) && result instanceof String text && isNotInScope(text)) {
            state.expectControl(checkpoint.toolCallId(), checkpoint.toolCallId() + ":" + digest(text), text);
        }
        return state;
    }

    static boolean matches(Object interruption, String id) {
        return interruption instanceof ToolInterruptionState state && state.getInterruptedTools().stream()
                .anyMatch(tool -> tool.getToolCall() != null && id.equals(tool.getToolCall().getId()));
    }

    private static boolean isNotInScope(String payload) {
        try {
            com.fasterxml.jackson.databind.JsonNode value = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(payload);
            return value != null && value.isObject()
                    && "versatile_handoff_not_in_scope".equals(value.path("type").asText());
        } catch (java.io.IOException ignored) {
            return false;
        }
    }

    private static String digest(String text) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }
}
