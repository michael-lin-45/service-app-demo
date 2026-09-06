package com.mobileagent.app.observability;

import com.mobileagent.app.data.StreamChunk;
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
        Flux.just(StreamChunk.complete("CHAT", "ok"))
                .transform(inner -> AgentSpanScope.wrapL0("s1", "u1", "hello", () -> inner.doOnNext(v -> {
                    seenInside.set(AgentSpanContext.get() != null);
                    assertThat(AgentSpanContext.get().getAgentName()).isEqualTo("DomainRouter");
                    assertThat(AgentSpanContext.get().getAgentLayer()).isEqualTo("L0");
                })))
                .blockLast();
        assertThat(seenInside.get()).isTrue();
        assertThat(AgentSpanContext.get()).isNull();
    }
}
