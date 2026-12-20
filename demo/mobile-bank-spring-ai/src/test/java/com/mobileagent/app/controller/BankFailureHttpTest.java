package com.mobileagent.app.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.domain.DomainHandler;
import com.mobileagent.app.infrastructure.SseOutputAdapter;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.observability.*;
import com.mobileagent.app.router.domain.DomainRouter;
import com.mobileagent.app.router.registry.DomainServiceRegistry;
import org.junit.jupiter.api.Test;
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

@SpringBootTest(classes=BankFailureHttpTest.Server.class, webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties={"server.address=127.0.0.1","spring.main.banner-mode=off"})
class BankFailureHttpTest {
    @Configuration(proxyBeanMethods=false)
    @Import({ServletWebServerFactoryAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, JacksonAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class})
    static class Server {
        @Bean BankController bankController() {
            var router=mock(DomainRouter.class);
            when(router.route(anyString(),anyString(),anySet())).thenReturn(new DomainRouter.DomainResult("CHAT",null,"controlled"));
            DomainHandler handler=mock(DomainHandler.class);
            when(handler.handle(anyString(),anyString())).thenReturn(Flux.error(new IllegalStateException("SECRET-CANARY raw provider output")));
            var domains=new DomainServiceRegistry();domains.register("CHAT",handler);
            var metrics=mock(MetricsRegistry.class);
            return new BankController(router,domains,mock(MemorySessionStateStoreAdapter.class),new SseOutputAdapter(new ObjectMapper()),
                    mock(ObservabilityMetrics.class),mock(SessionBridge.class),metrics,new TurnLifecycleMetrics(metrics));
        }
    }
    @LocalServerPort int port;
    @Test void jsonNodeFailureReturnsSafeEnglishError() throws Exception { check("application/json","en-US","Chat is temporarily"); }
    @Test void sseNodeFailureReturnsSafeEnglishTerminalError() throws Exception { check("text/event-stream","en-US","Chat is temporarily"); }
    @Test void chineseNodeFailureKeepsChineseError() throws Exception { check("application/json","zh-CN","聊天服务"); }
    void check(String accept,String locale,String expected) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/bank/chat?sessionId=failure-"+UUID.randomUUID()))
                .timeout(Duration.ofSeconds(10)).header("Accept",accept).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"message\":\"controlled input\",\"locale\":\""+locale+"\"}")).build();
        var response=HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("ERROR",expected).doesNotContain("SECRET-CANARY","raw provider output");
        if(accept.equals("text/event-stream"))assertThat(response.body()).contains("\"terminal\":true","[DONE]");
    }
}
