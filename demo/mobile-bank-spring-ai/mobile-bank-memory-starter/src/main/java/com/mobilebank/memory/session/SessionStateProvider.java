package com.mobilebank.memory.session;

@FunctionalInterface
public interface SessionStateProvider<S extends SessionStateInterface> {
    S create(String sessionId);
    default S create() { return create(null); }
}
