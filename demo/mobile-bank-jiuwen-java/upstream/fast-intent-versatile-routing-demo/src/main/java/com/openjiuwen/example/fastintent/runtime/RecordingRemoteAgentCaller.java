/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.runtime;

import com.openjiuwen.service.app.controller.a2a.client.A2ARemoteAgentClient;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Demo assertions only; all remote outcomes come from the real A2A client.
 *
 * @since 0.1.1
 */
public final class RecordingRemoteAgentCaller implements RemoteAgentCaller, AutoCloseable {
    private final A2ARemoteAgentClient delegate;
    private final List<RemoteCall> calls = new CopyOnWriteArrayList<>();

    public RecordingRemoteAgentCaller(A2ARemoteAgentClient delegate) {
        this.delegate = delegate;
    }

    /**
     * Returns the recorded calls for scenario verification.
     *
     * @return recorded calls for scenario verification
     */
    public List<RemoteCall> calls() {
        return List.copyOf(calls);
    }

    /**
     * Records and delegates an A2A call with its event observer.
     *
     * @param call downstream A2A request
     * @param observer observer receiving downstream status and artifact events
     * @return future containing the downstream call outcome
     */
    public CompletableFuture<RemoteCallOutcome> callOutcome(RemoteCall call, EventObserver observer) {
        calls.add(call);
        return delegate.callOutcome(call, observer);
    }

    /**
     * Closes the resources owned by this component.
     */
    public void close() {
        delegate.shutdown();
    }
}
