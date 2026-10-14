/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.runtime;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Example-only request binding; execution and Task lifecycle stay in the existing Handler.
 *
 * @since 0.1.1
 */
public final class FastIntentJiuwenCoreAgentHandler extends JiuwenCoreAgentExtHandler {
    private final boolean enabled;
    private final FastIntentStreamEventFilter filter;

    public FastIntentJiuwenCoreAgentHandler(DeepAgent agent, boolean enabled, String prefix) {
        super(agent);
        this.enabled = enabled;
        this.filter = new FastIntentStreamEventFilter(prefix);
    }

    @Override
    protected boolean useRequestScopedSession(ServeRequest request) {
        return enabled;
    }

    @Override
    protected Object runnerSession(ServeRequest request) {
        Object inherited = super.runnerSession(request);
        if (!enabled || !(inherited instanceof AgentSessionApi session)) {
            return inherited;
        }
        Map<String, Object> results = new LinkedHashMap<>();
        if (request.getMetadata().get("runtime.remoteToolResults") instanceof Map<?, ?> remote) {
            remote.forEach((key, value) -> results.put(String.valueOf(key), value));
        }
        Map<String, Object> envs = new LinkedHashMap<>(session.getEnvs() == null ? Map.of() : session.getEnvs());
        envs.put(FastIntentInvocationStateFactory.ENTRY_KEY,
                new FastIntentInvocationStateFactory.Entry(
                        request.lastUserQuery() == null ? "" : request.lastUserQuery(), results,
                        request.getMetadata().containsKey("_interrupt")));
        if (!(getAgent() instanceof DeepAgent deepAgent)) {
            throw new IllegalStateException("Fast intent requires a DeepAgent");
        }
        return AgentSessionApi.create(session.getSessionId(), envs, deepAgent.getCard());
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        if (!enabled) {
            super.streamQuery(request, observer);
            return;
        }
        super.streamQuery(request, new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                if (!filter.isInternalFrame(chunk.getData())) {
                    observer.onNext(chunk);
                }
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
}
