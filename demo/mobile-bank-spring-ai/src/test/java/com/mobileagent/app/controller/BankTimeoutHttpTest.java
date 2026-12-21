package com.mobileagent.app.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.domain.DomainHandler;
import com.mobileagent.app.execution.L2TimeoutFixture;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.infrastructure.SseOutputAdapter;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.observability.*;
import com.mobileagent.app.router.domain.DomainRouter;
import com.mobileagent.app.router.registry.DomainServiceRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.autoconfigure.web.servlet.*;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.context.annotation.*;
import reactor.core.publisher.Flux;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@SpringBootTest(classes=BankTimeoutHttpTest.Server.class,webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties={"server.address=127.0.0.1","spring.main.banner-mode=off","orchestration.global.timeout-seconds=1"})
class BankTimeoutHttpTest {
    @Configuration(proxyBeanMethods=false)
    @Import({ServletWebServerFactoryAutoConfiguration.class,DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,JacksonAutoConfiguration.class,HttpMessageConvertersAutoConfiguration.class})
    static class Server {
        @Bean L2TimeoutFixture timeoutFixture() throws Exception { return new L2TimeoutFixture(false); }
        @Bean SessionBridge sessionBridge() {
            var bridge = mock(SessionBridge.class);
            when(bridge.freezeAcceptedTurn(any(), any(), any(), any())).thenCallRealMethod();
            return bridge;
        }
        @Bean BankController bankController(L2TimeoutFixture fixture, SessionBridge bridge) {
            var router=mock(DomainRouter.class);
            when(router.route(anyString(),anyString(),anySet())).thenReturn(new DomainRouter.DomainResult("CHAT",null,"controlled"));
            DomainHandler handler=mock(DomainHandler.class);
            when(handler.handle(anyString(),anyString())).thenAnswer(ignored -> Flux.defer(() -> {
                if ("outer-wait".equals(ignored.getArgument(1,String.class))) {
                    return Flux.<com.mobileagent.app.data.StreamChunk>never().doOnCancel(fixture.outerDisposals::incrementAndGet);
                }
                fixture.invoke(TurnContext.boundExecution());
                return Flux.just(com.mobileagent.app.data.StreamChunk.complete("CHAT","controlled completion"));
            }));
            var domains=new DomainServiceRegistry();domains.register("CHAT",handler);
            var metrics=mock(MetricsRegistry.class);
            return new BankController(router,domains,mock(MemorySessionStateStoreAdapter.class),new SseOutputAdapter(new ObjectMapper()),
                    mock(ObservabilityMetrics.class),bridge,metrics,new TurnLifecycleMetrics(metrics));
        }
    }
    @LocalServerPort int port;
    @Autowired L2TimeoutFixture fixture;
    @Autowired SessionBridge bridge;
    @Test void englishJsonTimeoutHasSafeTerminalErrorCode() throws Exception { check("application/json","en-US","timed out"); }
    @Test void englishSseTimeoutHasSafeTerminalErrorAndDone() throws Exception { check("text/event-stream","en-US","timed out"); }
    @Test void chineseJsonTimeoutKeepsChineseError() throws Exception { check("application/json","zh-CN","超时"); }
    @Test void requestDeadlineAlsoCoversWaitingOutsideL2() throws Exception {
        int before=fixture.outerDisposals.get();
        check("application/json","en-US","timed out","outer-wait",0);
        assertThat(fixture.outerDisposals.get()-before).isEqualTo(1);
    }
    private void check(String accept,String locale,String expected) throws Exception { check(accept,locale,expected,"controlled",1); }
    private void check(String accept,String locale,String expected,String message,int expectedModels) throws Exception {
        clearInvocations(bridge);int before=fixture.models.get();
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/bank/chat?sessionId=timeout-"+UUID.randomUUID()))
                .timeout(Duration.ofSeconds(10)).header("Accept",accept).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"message\":\""+message+"\",\"locale\":\""+locale+"\"}")).build();
        var response=HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("ERROR","TIMEOUT",expected).doesNotContain("controlled completion","COMPLETE");
        if(accept.equals("text/event-stream"))assertThat(response.body()).contains("[DONE]","\"terminal\":true");
        assertThat(fixture.models.get()-before).isEqualTo(expectedModels);assertThat(fixture.bodies).hasValue(0);
        // The HTTP response can arrive before the server finishes the terminal callback.
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                assertThat(mockingDetails(bridge).getInvocations().stream().filter(i -> i.getMethod().getName().equals("reportFrozenSession"))
                        .map(i -> i.getArguments()[8]).toList()).containsExactly("ERROR"));
    }
}
