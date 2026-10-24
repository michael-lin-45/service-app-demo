/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.session.BaseSession;
import java.util.HashMap;
import java.util.Map;

/** Per-request workflow session; carries no cross-request state. */
public final class WorkflowBankSessions {

    private WorkflowBankSessions() { }

    public static BaseSession newSession() {
        return newSession("wf-bank-" + java.util.UUID.randomUUID());
    }

    public static BaseSession newSession(String sessionId) {
        return new BaseSession() {
            private final String id = java.util.Objects.requireNonNull(sessionId);
            private final Map<String, Object> state = new HashMap<>();
            private final com.openjiuwen.core.session.config.Config config =
                    new com.openjiuwen.core.session.config.Config();

            @Override
            public com.openjiuwen.core.session.config.Config config() {
                return config;
            }

            @Override
            public com.openjiuwen.core.session.state.State state() {
                return null;
            }

            @Override
            public Object tracer() {
                return null;
            }

            @Override
            public com.openjiuwen.core.session.stream.StreamWriterManager streamWriterManager() {
                return null;
            }

            @Override
            public com.openjiuwen.core.session.callback.CallbackManager callbackManager() {
                return null;
            }

            @Override
            public String sessionId() {
                return id;
            }

            @Override
            public Object checkpointer() {
                return null;
            }

            @Override
            public String getSessionId() {
                return sessionId();
            }

            @Override
            public Object getState(String key) {
                return state.get(key);
            }

            @Override
            public void updateState(Map<String, Object> value) {
                state.putAll(value);
            }
        };
    }
}
