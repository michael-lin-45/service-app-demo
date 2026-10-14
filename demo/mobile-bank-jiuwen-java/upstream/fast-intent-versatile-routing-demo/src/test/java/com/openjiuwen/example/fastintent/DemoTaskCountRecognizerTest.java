/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.intent.model.TaskCountContext;
import com.openjiuwen.agents.intent.model.TaskCountDecision;
import com.openjiuwen.agents.intent.model.ProjectedMessage;
import com.openjiuwen.example.fastintent.mock.DemoTaskCountRecognizer;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Verifies task counting after negation filtering and sequential intent recognition.
 *
 * @since 0.1.1
 */
class DemoTaskCountRecognizerTest {
    @Test
    void recognizesSequentialTasksAfterRemovingNegatedIntents() {
        DemoTaskCountRecognizer recognizer = new DemoTaskCountRecognizer();
        for (String input : List.of("我想先查一查余额有多少钱，然后再转账", "先查余额，再转账", "查完余额后转账", "查余额并且订酒店")) {
            assertThat(recognizer.recognize(context(input))).isEqualTo(TaskCountDecision.MULTIPLE);
        }
        for (String input : List.of("不查余额了，先转账吧", "不转账了，查余额", "别订酒店了，我要转账")) {
            assertThat(recognizer.recognize(context(input))).isEqualTo(TaskCountDecision.SINGLE);
        }
        assertThat(recognizer.recognize(context("暂时不知道做什么"))).isEqualTo(TaskCountDecision.UNKNOWN);
    }

    private static TaskCountContext context(String query) {
        return new TaskCountContext(query, List.of(new ProjectedMessage("user", query)), "session", Map.of());
    }
}
