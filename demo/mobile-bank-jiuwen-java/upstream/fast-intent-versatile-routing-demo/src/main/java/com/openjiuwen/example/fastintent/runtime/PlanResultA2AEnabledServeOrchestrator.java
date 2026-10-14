/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.runtime;

import com.openjiuwen.harness.rails.TaskPlanningRail;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.orchestrator.A2AEnabledServeOrchestrator;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.a2aproject.sdk.server.tasks.TaskStore;

/**
 * Example-only output adapter that exposes completed plan-step summaries.
 *
 * @since 0.1.1
 */
public final class PlanResultA2AEnabledServeOrchestrator extends A2AEnabledServeOrchestrator {
    private final PlanStepResultPresenter presenter;

    public PlanResultA2AEnabledServeOrchestrator(AgentHandler agentHandler, TaskStore taskStore,
            RemoteAgentCaller remoteAgentCaller, ActiveStreamRegistry streamRegistry, String agentId,
            int maxConcurrency, int maxQueueSize, long queueTimeoutSeconds, TaskPlanningRail taskPlanningRail) {
        super(agentHandler, taskStore, remoteAgentCaller, streamRegistry, agentId, maxConcurrency, maxQueueSize,
                queueTimeoutSeconds);
        this.presenter = new PlanStepResultPresenter(taskPlanningRail);
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        return presenter.decorate(request.getConversationId(), super.query(request));
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        super.streamQuery(request, new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                observer.onNext(presenter.decorate(request.getConversationId(), chunk));
            }

            @Override
            public void onError(Throwable error) {
                observer.onError(error);
            }

            @Override
            public void onComplete() {
                observer.onComplete();
            }

            @Override
            public boolean isCancelled() {
                return observer.isCancelled();
            }
        });
    }

    @Override
    public void resetConversation(String conversationId) {
        super.resetConversation(conversationId);
        presenter.clear(conversationId);
    }
}
