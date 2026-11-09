package com.mobileagent.app.router.subgraph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.RoutingResult;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.observability.ObsChatModel;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.retry.backoff.BackOffInterruptedException;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.concurrent.CancellationException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class SubGraphRouterCancellationTest {
    @AfterEach void clear() { Thread.interrupted(); AgentSpanContext.clear(); }

    private static class CountingRegistry extends SubGraphRegistry {
        int recoveries;
        CountingRegistry() { super(new SubGraphProperties()); register("TRANSFER", "转账", "receiver,amount", true, "OPERATION", "转账"); }
        @Override public String guessIntentFromInput(String input) { recoveries++; return super.guessIntentFromInput(input); }
    }

    @Test void backoffInterruptionCannotBecomeUnknownThenKeywordRecovery() {
        CountingRegistry registry = new CountingRegistry();
        ChatModel provider = mock(ChatModel.class);
        when(provider.call(any(Prompt.class))).thenThrow(new BackOffInterruptedException("interrupted retry", new InterruptedException()));
        var meters = new SimpleMeterRegistry();
        try {
            var router = new SubGraphRouter(ChatClient.create(new ObsChatModel(provider, meters, "test", "L1-LLM2", "SubGraphRouter")), registry, new ObjectMapper());
            var resolver = new SubGraphResolver(router, registry);
            assertThatThrownBy(() -> resolver.resolve("cancel-case", "我要转账", RoutingResult.builder().routeType("SWITCH").build(),
                    List.of(), false, null, "prompts/l1-intention-rules.st", "TRANSFER"))
                    .isInstanceOf(CancellationException.class);
            assertThat(registry.recoveries).isZero();
        } finally { meters.close(); }
    }

    @Test void ordinaryProviderFailureStillUsesExistingKeywordRecovery() {
        CountingRegistry registry = new CountingRegistry();
        ChatModel provider = mock(ChatModel.class);
        when(provider.call(any(Prompt.class))).thenThrow(new IllegalStateException("provider unavailable"));
        var router = new SubGraphRouter(ChatClient.create(provider), registry, new ObjectMapper());
        var result = new SubGraphResolver(router, registry).resolve("error-case", "我要转账", RoutingResult.builder().routeType("SWITCH").build(),
                List.of(), false, null, "prompts/l1-intention-rules.st", "TRANSFER");
        assertThat(result.getIntentName()).isEqualTo("TRANSFER");
        assertThat(registry.recoveries).isEqualTo(1);
    }

    @Test void wrappedSocketTimeoutIsNotClassifiedAsThreadInterruption() {
        CountingRegistry registry = new CountingRegistry();
        ChatModel provider = mock(ChatModel.class);
        when(provider.call(any(Prompt.class))).thenThrow(new IllegalStateException(new SocketTimeoutException("read timeout")));
        var router = new SubGraphRouter(ChatClient.create(provider), registry, new ObjectMapper());
        var result = router.rewriteAndIdentify("timeout-case", "我要转账", RoutingResult.builder().routeType("SWITCH").build(),
                null, null, null, "prompts/l1-intention-rules.st", List.of(), "TRANSFER");
        assertThat(result.getIntentName()).isEqualTo("UNKNOWN");
    }
}
