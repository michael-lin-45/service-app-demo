package com.mobileagent.app.controller;

import com.mobileagent.app.execution.CancellationFlowFixture;
import com.mobileagent.app.i18n.TurnContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.autoconfigure.web.servlet.*;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.context.annotation.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = BankCancellationHttpTest.Server.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "spring.main.banner-mode=off"})
class BankCancellationHttpTest {
    @Configuration(proxyBeanMethods = false)
    @Import({ServletWebServerFactoryAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, JacksonAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class})
    static class Server {
        @Bean CancellationFlowFixture fixture() throws Exception { return new CancellationFlowFixture(); }
        @Bean BankController bankController(CancellationFlowFixture fixture) { return fixture.controller; }
    }
    @LocalServerPort int port;
    @Autowired CancellationFlowFixture fixture;

    @Test void realSseDisconnectCancelsBlockedModelAndNextRequestStillWorks() throws Exception {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/bank/chat?sessionId=cancel-http"))
                .header("Accept", "text/event-stream").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"message\":\"我要转账\",\"locale\":\"en-US\"}")).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(body.read()).isNotEqualTo(-1); // actual committed SSE heartbeat
            assertThat(fixture.modelEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(fixture.activeTurns).hasValue(1);
        }
        assertThat(fixture.modelInterrupted.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(fixture.turnCancelled.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(fixture.tokenMarkedBeforeInterrupt).isTrue();
        assertThat(fixture.activeTurns).hasValue(0);
        assertThat(fixture.modelCalls).hasValue(1);
        assertThat(fixture.keywordRecoveries).hasValue(0);
        assertThat(fixture.graphBodies).hasValue(0);
        assertThat(TurnContext.get(fixture.firstTurn.get().turnId())).isNull();
        var healthy = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/bank/chat?sessionId=healthy-http"))
                .header("Accept", "application/json").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"message\":\"我要转账\",\"locale\":\"zh-CN\"}")).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(healthy.statusCode()).isEqualTo(200);
        assertThat(healthy.body()).contains("controlled completion");
        assertThat(fixture.graphBodies).hasValue(1);
        assertThat(fixture.activeTurns).hasValue(0);
    }
}
