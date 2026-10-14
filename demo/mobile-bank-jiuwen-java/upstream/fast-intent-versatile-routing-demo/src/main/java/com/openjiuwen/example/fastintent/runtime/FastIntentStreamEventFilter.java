/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Removes synthetic model/tool diagnostic frames; interrupt and business events remain intact.
 *
 * @since 0.1.1
 */
public final class FastIntentStreamEventFilter {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String prefix;

    public FastIntentStreamEventFilter(String prefix) {
        this.prefix = prefix;
    }

    /**
     * Checks whether a stream frame contains internal fast-intent control information.
     *
     * @param value stream frame to inspect
     * @return true if the frame contains internal control information
     */
    public boolean isInternalFrame(Object value) {
        JsonNode tree = MAPPER.valueToTree(value);
        String type = tree.path("type").asText();
        boolean controllerDiagnostic = "controller_output".equals(type)
                && "task_interaction".equals(tree.path("payload").path("type").asText());
        if (!java.util.Set.of("llm_output", "tool_output").contains(type) && !controllerDiagnostic) {
            return false;
        }
        return java.util.stream.Stream.concat(tree.findValues("id").stream(), tree.findValues("tool_call_id").stream())
                .anyMatch(id -> id.isTextual() && id.asText().startsWith(prefix));
    }
}
