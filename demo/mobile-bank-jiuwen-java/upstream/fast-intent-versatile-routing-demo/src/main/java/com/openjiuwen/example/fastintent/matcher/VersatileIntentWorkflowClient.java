/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.matcher;

import com.openjiuwen.agents.intent.exception.IntentMatchException;
import com.openjiuwen.agents.intent.model.ProjectedMessage;

import java.util.List;

/**
 * Example-local customer protocol. Tests replace the network at this boundary.
 *
 * @since 0.1.1
 */
@FunctionalInterface
public interface VersatileIntentWorkflowClient {
    /**
     * Runs the intent workflow on the supplied business query and message history.
     *
     * @param query current user business input
     * @param messages projected business conversation history
     * @return raw workflow response in the customer protocol
     */
    String match(String query, List<ProjectedMessage> messages);

    /**
     * Runs the intent workflow on the supplied business query and message history.
     *
     * @param conversationId conversation identifier for the workflow invocation
     * @param query current user business input
     * @param messages projected business conversation history
     * @return raw workflow response in the customer protocol
     */
    default String match(String conversationId, String query, List<ProjectedMessage> messages) {
        return match(query, messages);
    }

    /**
     * Starts one workflow request. The default preserves existing synchronous test clients;
     * network clients override it with a cancellable request.
     *
     * @param conversationId conversation identifier
     * @param query current user business input
     * @param messages projected business history
     * @return one request handle
     */
    default WorkflowCall start(String conversationId, String query, List<ProjectedMessage> messages) {
        return new WorkflowCall() {
            private volatile boolean cancelled;

            @Override
            public String await() {
                if (cancelled) {
                    throw new IntentMatchException("VERSATILE_HTTP_CANCELLED");
                }
                String response = match(conversationId, query, messages);
                if (cancelled) {
                    throw new IntentMatchException("VERSATILE_HTTP_CANCELLED");
                }
                return response;
            }

            @Override
            public void cancel() {
                cancelled = true;
            }
        };
    }

    /**
     * One workflow request, independently cancellable by its owner.
     */
    interface WorkflowCall {
        /**
         * Waits for the response or a diagnostic failure.
         *
         * @return raw workflow response
         */
        String await();

        /**
         * Cancels this request without affecting other sessions.
         */
        void cancel();
    }
}
