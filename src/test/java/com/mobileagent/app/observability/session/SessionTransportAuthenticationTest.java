package com.mobileagent.app.observability.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.observability.config.ObservabilityProperties;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.assertj.core.api.Assertions.*;

class SessionTransportAuthenticationTest {
    @Configuration(proxyBeanMethods=false)
    @EnableConfigurationProperties(ObservabilityProperties.class)
    static class PropertiesConfiguration {}

    @Test void missingCredentialSendsNoAuthorizationAndLeaves401AsPermanentFailure() throws Exception {
        AtomicReference<String> received=new AtomicReference<>();
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/v1/sessions/events",exchange->{
            received.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(401,-1);
            exchange.close();
        });
        server.start();
        try {
            new ApplicationContextRunner()
                .withUserConfiguration(PropertiesConfiguration.class,SessionOutboxConfiguration.class)
                .withBean(ObjectMapper.class,()->new ObjectMapper().findAndRegisterModules())
                .withBean(JdbcTemplate.class,()->new JdbcTemplate(new DriverManagerDataSource(
                    "jdbc:h2:mem:source-auth-missing-"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","")))
                .withPropertyValues("observability.session.backend-url=http://127.0.0.1:"+server.getAddress().getPort())
                .run(context->{
                    assertThat(context).hasNotFailed();
                    try {
                        DeliveryResult result=context.getBean(SessionEventTransport.class).send(SessionEvent.create(
                            SessionEventType.TURN_COMPLETED,"native-auth-missing","turn-auth-missing",null,null,null,
                            "bank.chat","COMPLETED",null,Map.of("intent","CHAT")));
                        assertThat(received.get()).isNull();
                        assertThat(result.statusCode()).isEqualTo(401);
                        assertThat(result.permanentFailure()).isTrue();
                    }catch(Exception ex){throw new AssertionError("Owned no-credential transport failed; details omitted");}
                });
        } finally {server.stop(0);}
    }

    @Test void wrongCredential401RemainsPermanentAndIsNotRetriedByTransport() throws Exception {
        String credential=UUID.randomUUID().toString();
        AtomicReference<String> received=new AtomicReference<>();
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/v1/sessions/events",exchange->{
            received.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(401,-1);
            exchange.close();
        });
        server.start();
        try {
            new ApplicationContextRunner()
                .withUserConfiguration(PropertiesConfiguration.class,SessionOutboxConfiguration.class)
                .withBean(ObjectMapper.class,()->new ObjectMapper().findAndRegisterModules())
                .withBean(JdbcTemplate.class,()->new JdbcTemplate(new DriverManagerDataSource(
                    "jdbc:h2:mem:source-auth-wrong-"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","")))
                .withPropertyValues("observability.session.backend-url=http://127.0.0.1:"+server.getAddress().getPort(),
                    "OBS_INGEST_TOKEN="+credential)
                .run(context->{
                    assertThat(context).hasNotFailed();
                    try {
                        DeliveryResult result=context.getBean(SessionEventTransport.class).send(SessionEvent.create(
                            SessionEventType.TURN_COMPLETED,"native-auth-wrong","turn-auth-wrong",null,null,null,
                            "bank.chat","COMPLETED",null,Map.of("intent","CHAT")));
                        assertThat(("Bearer "+credential).equals(received.get())).isTrue();
                        assertThat(result.statusCode()).isEqualTo(401);
                        assertThat(result.permanentFailure()).isTrue();
                    }catch(Exception ex){throw new AssertionError("Owned wrong-credential transport failed; details omitted");}
                });
        } finally {server.stop(0);}
    }

    @Test void configuredOutboxTransportAuthenticatesTheRealVersionedHttpRequest() throws Exception {
        String credential=UUID.randomUUID().toString();
        AtomicReference<String> received=new AtomicReference<>();
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/v1/sessions/events",exchange->{
            received.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(("Bearer "+credential).equals(received.get())?202:401,-1);
            exchange.close();
        });
        server.start();
        try {
            new ApplicationContextRunner()
                .withUserConfiguration(PropertiesConfiguration.class,SessionOutboxConfiguration.class)
                .withBean(ObjectMapper.class,()->new ObjectMapper().findAndRegisterModules())
                .withBean(JdbcTemplate.class,()->new JdbcTemplate(new DriverManagerDataSource(
                    "jdbc:h2:mem:source-auth-"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","")))
                .withPropertyValues("observability.session.backend-url=http://127.0.0.1:"+server.getAddress().getPort(),
                    "OBS_INGEST_TOKEN="+credential)
                .run(context->{
                    assertThat(context).hasNotFailed();
                    try {
                        DeliveryResult result=context.getBean(SessionEventTransport.class).send(SessionEvent.create(
                            SessionEventType.TURN_COMPLETED,"native-auth","turn-auth",null,null,null,
                            "bank.chat","COMPLETED",null,Map.of("intent","CHAT")));
                        // Do not print or assert the secret-bearing header in failure diagnostics.
                        assertThat(result.successful()).isTrue();
                        assertThat(("Bearer "+credential).equals(received.get())).isTrue();
                    }catch(Exception ex){throw new AssertionError("Owned HTTP transport failed; details omitted");}
                });
        } finally {server.stop(0);}
    }

    @Test void configuredOutboxTransportDoesNotForwardMachineCredentialAcrossRedirects() throws Exception {
        String credential=UUID.randomUUID().toString();
        AtomicReference<String> sourceAuthorization=new AtomicReference<>();
        AtomicReference<String> redirectedAuthorization=new AtomicReference<>();
        HttpServer target=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        target.createContext("/redirected",exchange->{
            redirectedAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(202,-1);
            exchange.close();
        });
        target.start();
        HttpServer source=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        source.createContext("/api/v1/sessions/events",exchange->{
            sourceAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Location","http://127.0.0.1:"+target.getAddress().getPort()+"/redirected");
            exchange.sendResponseHeaders(302,-1);
            exchange.close();
        });
        source.start();
        try {
            new ApplicationContextRunner()
                .withUserConfiguration(PropertiesConfiguration.class,SessionOutboxConfiguration.class)
                .withBean(ObjectMapper.class,()->new ObjectMapper().findAndRegisterModules())
                .withBean(JdbcTemplate.class,()->new JdbcTemplate(new DriverManagerDataSource(
                    "jdbc:h2:mem:source-auth-redirect-"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","")))
                .withPropertyValues("observability.session.backend-url=http://127.0.0.1:"+source.getAddress().getPort(),
                    "OBS_INGEST_TOKEN="+credential)
                .run(context->{
                    assertThat(context).hasNotFailed();
                    try {
                        DeliveryResult result=context.getBean(SessionEventTransport.class).send(SessionEvent.create(
                            SessionEventType.TURN_COMPLETED,"native-auth-redirect","turn-auth-redirect",null,null,null,
                            "bank.chat","COMPLETED",null,Map.of("intent","CHAT")));
                        assertThat(result.statusCode()).isEqualTo(302);
                        assertThat(("Bearer "+credential).equals(sourceAuthorization.get())).isTrue();
                        assertThat(redirectedAuthorization.get()==null).isTrue();
                    }catch(Exception ex){throw new AssertionError("Owned redirect transport failed; details omitted");}
                });
        } finally {
            source.stop(0);
            target.stop(0);
        }
    }
}
