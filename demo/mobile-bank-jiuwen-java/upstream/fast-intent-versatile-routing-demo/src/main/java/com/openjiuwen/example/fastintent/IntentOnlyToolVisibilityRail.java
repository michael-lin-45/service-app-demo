/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent;

import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import java.util.List;

/**
 * Keeps the internal A2A transport Tool executable without exposing it to the planning model.
 *
 * @since 0.1.1
 */
public final class IntentOnlyToolVisibilityRail extends AgentRail {
    private static final String A2A_DELEGATE = "a2a_delegate";

    @Override
    public int getPriority() {
        return 20;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext context) {
        if (!(context.getInputs() instanceof ModelCallInputs inputs) || inputs.getTools() == null) {
            return;
        }
        List<ToolInfo> visible = inputs.getTools().stream()
                .filter(tool -> tool != null && !A2A_DELEGATE.equals(tool.getName())).toList();
        inputs.setTools(visible);
    }
}
