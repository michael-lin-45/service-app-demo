package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.WorkflowOutput;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;

import java.util.Map;

/** Preserves an explicit domain business result across the orchestration summary boundary. */
public final class OrchestrationBusinessResultBridge {
    private OrchestrationBusinessResultBridge() {
    }

    public static void write(Map<String, Object> state, WorkflowOutput output) {
        if (state == null || output == null
                || isBlank(output.getBusinessType())
                || isBlank(output.getBusinessResultCode())) {
            return;
        }
        state.put(OrchestrationStateKeys.LAST_BUSINESS_TYPE, output.getBusinessType());
        state.put(OrchestrationStateKeys.LAST_BUSINESS_RESULT_CODE, output.getBusinessResultCode());
    }

    public static StreamChunk attach(StreamChunk chunk, OverAllState state) {
        if (chunk == null || state == null) {
            return chunk;
        }
        String businessType = text(state, OrchestrationStateKeys.LAST_BUSINESS_TYPE);
        String resultCode = text(state, OrchestrationStateKeys.LAST_BUSINESS_RESULT_CODE);
        if (isBlank(businessType) || isBlank(resultCode)) {
            return chunk;
        }
        return chunk.withBusinessResult(businessType, resultCode);
    }

    private static String text(OverAllState state, String key) {
        Object value = state.value(key).orElse(null);
        return value == null ? null : value.toString();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
