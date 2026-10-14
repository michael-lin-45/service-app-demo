/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.intent.fast.FastIntentCheckpoint;
import com.openjiuwen.agents.intent.fast.FastIntentInvocationKind;
import com.openjiuwen.agents.intent.fast.FastIntentInvocationState;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.Session;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptEntry;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptionState;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Verifies that continuation evidence is saved only for the interrupted tool call. */
class FastIntentInvocationBindingRailTest {
    @Test
    void persistsTheMatchingCheckpointAndClearsUnrelatedEvidence() {
        FastIntentCheckpoint checkpoint = new FastIntentCheckpoint("fast-intent:one", 0, Set.of(), Set.of("balance"));
        FastIntentInvocationState invocation = new FastIntentInvocationState(
                FastIntentInvocationKind.REMOTE_RESULT_RESUME, "余额", checkpoint);
        TestSession session = new TestSession();
        AgentCallbackContext context = AgentCallbackContext.builder().session(session)
                .extra(Map.of("run_context", Map.of(FastIntentInvocationState.KEY, invocation))).build();
        FastIntentInvocationBindingRail rail = new FastIntentInvocationBindingRail();

        session.state.put(ToolInterruptionState.INTERRUPTION_KEY, interruption("fast-intent:one"));
        rail.afterInvoke(context);
        assertThat(session.getState(FastIntentInvocationState.CHECKPOINT_KEY)).isEqualTo(checkpoint);

        session.state.put(ToolInterruptionState.INTERRUPTION_KEY, interruption("fast-intent:other"));
        rail.afterInvoke(context);
        assertThat(session.state).containsKey(FastIntentInvocationState.CHECKPOINT_KEY);
        assertThat(session.getState(FastIntentInvocationState.CHECKPOINT_KEY)).isNull();
    }

    private static ToolInterruptionState interruption(String id) {
        ToolInterruptEntry entry = ToolInterruptEntry.builder().toolCall(ToolCall.builder().id(id).build()).build();
        return ToolInterruptionState.builder().interruptedTools(List.of(entry)).build();
    }

    private static final class TestSession implements Session {
        private final Map<String, Object> state = new HashMap<>();

        @Override
        public String getSessionId() {
            return "session-1";
        }

        @Override
        public Object getState(String key) {
            return state.get(key);
        }

        @Override
        public void updateState(Map<String, Object> values) {
            state.putAll(values);
        }
    }
}
