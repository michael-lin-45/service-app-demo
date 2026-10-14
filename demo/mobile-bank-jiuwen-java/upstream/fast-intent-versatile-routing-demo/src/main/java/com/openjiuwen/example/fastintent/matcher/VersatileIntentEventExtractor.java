/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.matcher;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agents.intent.exception.IntentMatchException;

import java.util.ArrayList;
import java.util.List;

/**
 * Parses complete SSE events and rejects duplicate completed result nodes.
 *
 * @since 0.1.1
 */
public final class VersatileIntentEventExtractor {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String resultNode;

    public VersatileIntentEventExtractor(String resultNode) {
        if (resultNode == null || resultNode.isBlank()) {
            throw new IllegalArgumentException("Missing result node");
        }
        this.resultNode = resultNode;
    }

    /**
     * Extracts the unique intent result from the configured SSE result node.
     *
     * @param sse complete workflow response in SSE format
     * @return unique completed intent result from the configured result node
     */
    public String extract(String sse) {
        List<String> results = new ArrayList<>();
        StringBuilder data = new StringBuilder();
        if (sse == null) {
            throw new IntentMatchException("VERSATILE_SSE_MISSING");
        }
        for (String line : sse.lines().toList()) {
            if (line.isBlank()) {
                if (!data.isEmpty()) {
                    accept(data.toString(), results);
                    data.setLength(0);
                }
            } else if (line.startsWith("data:")) {
                if (!data.isEmpty()) {
                    data.append('\n');
                }
                data.append(line.substring(5).stripLeading());
            } else {
                // Ignore SSE metadata and comments; only data fields carry the workflow payload.
                continue;
            }
        }
        if (!data.isEmpty()) {
            throw new IntentMatchException("VERSATILE_SSE_TRUNCATED");
        }
        if (results.size() != 1) {
            throw new IntentMatchException("VERSATILE_RESULT_COUNT_INVALID");
        }
        return results.get(0);
    }

    private void accept(String json, List<String> results) {
        try {
            JsonNode event = MAPPER.readTree(json);
            if (event == null || !event.isObject()) {
                throw new IntentMatchException("VERSATILE_SSE_INVALID");
            }
            if ("exception".equals(event.path("event").asText()) || "error".equals(event.path("event").asText())) {
                throw new IntentMatchException("VERSATILE_WORKFLOW_FAILED");
            }
            JsonNode data = event.path("data");
            if (!resultNode.equals(data.path("node_name").asText()) || !data.path("is_finished").isBoolean()
                    || !data.path("is_finished").booleanValue()) {
                return;
            }
            if (!data.has("summary")) {
                return;
            }
            JsonNode summary = data.get("summary");
            if (!summary.isTextual() || summary.asText().isBlank()
                    || !summary.asText().matches("[\\p{L}\\p{N}_.:-]+")) {
                throw new IntentMatchException("VERSATILE_INTENT_ID_INVALID");
            }
            results.add(summary.asText());
        } catch (JsonProcessingException exception) {
            throw new IntentMatchException("VERSATILE_SSE_INVALID");
        }
    }
}
