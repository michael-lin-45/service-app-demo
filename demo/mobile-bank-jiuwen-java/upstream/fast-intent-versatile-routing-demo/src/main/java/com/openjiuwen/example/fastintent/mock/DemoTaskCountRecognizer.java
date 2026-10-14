/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.mock;

import com.openjiuwen.agents.intent.model.TaskCountContext;
import com.openjiuwen.agents.intent.model.TaskCountDecision;
import com.openjiuwen.agents.intent.spi.TaskCountRecognizer;
import com.openjiuwen.example.handoff.mock.FastIntentMockWorkflows;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deterministic demo fixture, not a production task-count algorithm.
 *
 * @since 0.1.1
 */
public final class DemoTaskCountRecognizer implements TaskCountRecognizer {
    private final AtomicInteger calls = new AtomicInteger();

    /**
     * Returns the recorded calls for scenario verification.
     *
     * @return number of recognizer or mock model invocations
     */
    public int calls() {
        return calls.get();
    }

    @Override
    public TaskCountDecision recognize(TaskCountContext context) {
        calls.incrementAndGet();
        String query = context.query();
        if (query.contains("同时")) {
            return TaskCountDecision.MULTIPLE;
        }
        int positiveIntentCount = FastIntentMockWorkflows.positiveIntents(query).size();
        if (positiveIntentCount > 1) {
            return TaskCountDecision.MULTIPLE;
        }
        if (positiveIntentCount == 1) {
            return TaskCountDecision.SINGLE;
        }
        return TaskCountDecision.UNKNOWN;
    }
}
