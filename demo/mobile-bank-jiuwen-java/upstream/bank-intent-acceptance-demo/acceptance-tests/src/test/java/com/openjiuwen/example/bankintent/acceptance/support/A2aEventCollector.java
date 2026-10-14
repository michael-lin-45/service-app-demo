/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.acceptance.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 把一次 A2A 驱动的原始 SSE 事件归一为可断言的序列视图：状态序列、Artifact 名称序列、
 * 事件级顺序/包含判断（C3/C4/G1 组）。
 *
 * @since 0.1.0
 */
public final class A2aEventCollector {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final List<String> dataEvents;
    private final List<String> states = new ArrayList<>();
    private final List<String> artifacts = new ArrayList<>();

    public A2aEventCollector(DriveResult result) {
        this.dataEvents = result.dataEvents();
        for (String payload : dataEvents) {
            collectEvent(payload);
        }
    }

    private void collectEvent(String payload) {
        try {
            JsonNode event = MAPPER.readTree(payload);
            JsonNode resultNode = event.path("result");
            collectStatus(resultNode.path("statusUpdate"));
            collectArtifact(resultNode.path("artifactUpdate"));
        } catch (IOException ignored) {
            // 非 JSON 或部分事件，跳过
        }
    }

    private void collectStatus(JsonNode statusUpdate) {
        if (statusUpdate.isMissingNode()) {
            return;
        }
        JsonNode state = statusUpdate.path("status").path("state");
        if (state.isTextual() && !state.asText().isBlank()) {
            states.add(state.asText());
        }
    }

    private void collectArtifact(JsonNode artifactUpdate) {
        if (artifactUpdate.isMissingNode()) {
            return;
        }
        JsonNode parts = artifactUpdate.path("artifact").path("parts");
        if (parts.isArray()) {
            for (JsonNode part : parts) {
                JsonNode type = part.path("data").path("type");
                if (type.isTextual() && !type.asText().isBlank()) {
                    artifacts.add(type.asText());
                }
            }
        }
    }

    /**
     * 状态 token 序列（按出现顺序，如 {@code SUBMITTED} → {@code WORKING} → {@code COMPLETED}）。
     *
     * @return 状态 token 序列
     */
    public List<String> stateSequence() {
        return states;
    }

    /**
     * Artifact 名称序列（如 {@code bank_plan_progress}）。
     *
     * @return Artifact 名称序列
     */
    public List<String> artifactNames() {
        return artifacts;
    }

    /**
     * 是否出现过指定 Artifact 名称。
     *
     * @param name
     *            Artifact 名称
     * @return 是否出现过
     */
    public boolean hasArtifact(String name) {
        return artifacts.contains(name);
    }

    /**
     * 某子串首次出现的事件下标；不存在返回 -1。
     *
     * @param needle
     *            待匹配子串
     * @return 首次出现的事件下标，不存在为 -1
     */
    public int indexOf(String needle) {
        String normalizedNeedle = normalize(needle);
        for (int i = 0; i < dataEvents.size(); i++) {
            if (normalize(dataEvents.get(i)).contains(normalizedNeedle)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 事件级顺序：{@code first} 是否严格先于 {@code second}。
     *
     * @param first
     *            应先出现的事件子串
     * @param second
     *            应后出现的事件子串
     * @return {@code first} 是否严格先于 {@code second}
     */
    public boolean ordered(String first, String second) {
        int firstIndex = indexOf(first);
        int secondIndex = indexOf(second);
        return firstIndex >= 0 && secondIndex >= 0 && firstIndex < secondIndex;
    }

    private static String normalize(String value) {
        return value.toLowerCase(Locale.ROOT);
    }
}