package com.mobileagent.app.observability;

import reactor.core.publisher.Flux;

import java.util.function.Supplier;

/** Ensures AgentSpanContext is cleared on the same worker that set it. */
public final class AgentSpanScope {

    private AgentSpanScope() {
    }

    public static <T> Flux<T> wrapL0(String sessionId, String userId, Supplier<Flux<T>> inner) {
        return Flux.defer(() -> {
            AgentSpanContext.set("L0", "BankController", null, sessionId, userId);
            return inner.get().doFinally(signal -> AgentSpanContext.clear());
        });
    }
}
