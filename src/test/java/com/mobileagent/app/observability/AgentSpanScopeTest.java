package com.mobileagent.app.observability;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class AgentSpanScopeTest {

    @AfterEach
    void clear() {
        AgentSpanContext.clear();
    }

    @Test
    void clearsThreadLocalAfterSequenceCompletes() {
        AtomicBoolean seenInside = new AtomicBoolean();
        Flux.just("ok")
                .transform(inner -> AgentSpanScope.wrapL0("s1", "u1", () -> inner.doOnNext(v -> {
                    seenInside.set(AgentSpanContext.get() != null);
                })))
                .blockLast();
        assertThat(seenInside.get()).isTrue();
        assertThat(AgentSpanContext.get()).isNull();
    }
}
