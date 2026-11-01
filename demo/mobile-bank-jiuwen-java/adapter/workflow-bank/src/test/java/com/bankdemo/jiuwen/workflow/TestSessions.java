/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.session.BaseSession;
import java.util.HashMap;
import java.util.Map;

/** Minimal session shared by the module tests. */
public final class TestSessions {

    private TestSessions() { }

    public static BaseSession newSession() {
        return new BaseSession() {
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
                return "wf-test-session";
            }

            @Override
            public Object checkpointer() {
                return null;
            }

            @Override
            public String getSessionId() {
                return "wf-test-session";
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
