package com.mobileagent.app.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.WorkflowOutput;
import com.mobileagent.app.data.WorkflowStatus;
import com.mobileagent.app.domain.DomainHandler;
import com.mobileagent.app.infrastructure.SseOutputAdapter;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.observability.ObservabilityMetrics;
import com.mobileagent.app.observability.SessionBridge;
import com.mobileagent.app.observability.TurnLifecycleMetrics;
import com.mobileagent.app.router.domain.DomainRouter;
import com.mobileagent.app.router.registry.DomainServiceRegistry;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BankControllerRerouteContractTest {

    @Test
    void internalRerouteIsHiddenAndSecondDomainCompletes() {
        DomainRouter router = mock(DomainRouter.class);
        when(router.route(
                anyString(), anyString(), ArgumentMatchers.<Set<String>>any())).thenAnswer(invocation -> {
            Set<String> excluded = invocation.getArgument(2);
            return excluded.contains("WEALTH")
                    ? new DomainRouter.DomainResult("TRANSFER", null, "test-transfer")
                    : new DomainRouter.DomainResult("WEALTH", null, "test-wealth");
        });

        DomainHandler wealth = mock(DomainHandler.class);
        when(wealth.handle(anyString(), anyString()))
                .thenReturn(Flux.just(StreamChunk.reroute("TRANSFER", "资金操作")));
        DomainHandler transfer = mock(DomainHandler.class);
        when(transfer.handle(anyString(), anyString()))
                .thenReturn(Flux.just(StreamChunk.complete("TRANSFER", "转账流程已接管")));

        DomainServiceRegistry registry = mock(DomainServiceRegistry.class);
        when(registry.getHandler("WEALTH")).thenReturn(wealth);
        when(registry.getHandler("TRANSFER")).thenReturn(transfer);

        TurnLifecycleMetrics lifecycle = mock(TurnLifecycleMetrics.class);
        when(lifecycle.instrument(
                anyString(), ArgumentMatchers.<Flux<StreamChunk>>any(), ArgumentMatchers.any()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        SessionBridge sessionBridge = mock(SessionBridge.class);
        when(sessionBridge.freezeAcceptedTurn(any(), any(), any(), any())).thenCallRealMethod();

        BankController controller = new BankController(
                router,
                registry,
                mock(MemorySessionStateStoreAdapter.class),
                new SseOutputAdapter(new ObjectMapper()),
                mock(ObservabilityMetrics.class),
                sessionBridge,
                mock(MetricsRegistry.class),
                lifecycle);
        ReflectionTestUtils.setField(controller, "maxRerouteAttempts", 3);
        ReflectionTestUtils.setField(controller, "memoryStrategy", "explicit");

        Object response = controller.chat(
                "session-1",
                Map.of("message", "转账到理财产品"),
                MediaType.APPLICATION_JSON_VALUE,
                mock(HttpServletResponse.class));

        assertThat(response).isInstanceOfSatisfying(WorkflowOutput.class, output -> {
            assertThat(output.getStatus()).isEqualTo(WorkflowStatus.COMPLETED);
            assertThat(output.getIntent()).isEqualTo("TRANSFER");
            assertThat(output.getContent()).isEqualTo("转账流程已接管");
        });
        verify(wealth).handle("session-1", "转账到理财产品");
        verify(transfer).handle("session-1", "转账到理财产品");
    }
}
