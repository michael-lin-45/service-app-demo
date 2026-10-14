/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.runtime;

import com.openjiuwen.agents.intent.fast.FastIntentCheckpoint;
import com.openjiuwen.agents.intent.fast.FastIntentInvocationState;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptionState;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Session envs survive the DeepAgent task thread where arbitrary outer inputs do not.
 *
 * @since 0.1.1
 */
public final class FastIntentInvocationBindingRail extends AgentRail {
    @Override
    public int getPriority() {
        return 1000;
    }

    @Override
    public void beforeInvoke(AgentCallbackContext context) {
        if (!(context.getSession() instanceof AgentSessionApi session) || !(session.getEnv(
                FastIntentInvocationStateFactory.ENTRY_KEY) instanceof FastIntentInvocationStateFactory.Entry entry)) {
            return;
        }
        FastIntentInvocationState state = new FastIntentInvocationStateFactory().create(entry, session);
        Map<String, Object> run = new LinkedHashMap<>();
        if (context.getExtra().get("run_context") instanceof Map<?, ?> existing) {
            existing.forEach((key, value) -> run.put(String.valueOf(key), value));
        }
        run.put(FastIntentInvocationState.KEY, state);
        context.getExtra().put("run_context", run);
    }

    @Override
    public void beforeModelCall(AgentCallbackContext context) {
        // The declaration exists for Binder validation; A2A remains an internal Rail target.
        if (context.getInputs() instanceof ModelCallInputs inputs && inputs.getTools() != null) {
            inputs.setTools(inputs.getTools().stream().filter(tool -> !"a2a_delegate".equals(tool.getName())).toList());
        }
    }

    @Override
    public void afterInvoke(AgentCallbackContext context) {
        Optional<FastIntentInvocationState> invocationState = FastIntentInvocationState.from(context);
        if (invocationState.isEmpty() || context.getSession() == null) {
            return;
        }
        FastIntentInvocationState state = invocationState.orElseThrow();
        FastIntentCheckpoint checkpoint = state.checkpoint();
        Map<String, Object> update = new LinkedHashMap<>();
        Object interruption = context.getSession().getState(ToolInterruptionState.INTERRUPTION_KEY);
        boolean pending = FastIntentInvocationStateFactory.matches(interruption, checkpoint.toolCallId());
        update.put(FastIntentInvocationState.CHECKPOINT_KEY, pending ? checkpoint : null);
        context.getSession().updateState(update);
    }
}
