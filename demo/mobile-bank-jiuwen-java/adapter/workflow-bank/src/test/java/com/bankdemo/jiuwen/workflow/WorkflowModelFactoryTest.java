package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowModelFactoryTest {
    @Test void disabledThinkingIsExplicitInTheActualCoreHttpRequest() throws Exception { verifyRequest(false); }
    @Test void enabledThinkingRemainsExplicitInTheActualCoreHttpRequest() throws Exception { verifyRequest(true); }

    private void verifyRequest(boolean thinking) throws Exception {
        var request = new AtomicReference<JsonNode>();
        var json = new ObjectMapper();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            request.set(json.readTree(exchange.getRequestBody()));
            byte[] response = "{\"id\":\"local-response\",\"object\":\"chat.completion\",\"model\":\"local-model\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"{}\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var out = exchange.getResponseBody()) { out.write(response); }
        });
        server.start();
        try {
            var factory = WorkflowModelFactory.configured("http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "local-test-key", "local-model", thinking, model -> model);
            assertEquals("{}", factory.get().invoke(List.of(new UserMessage("test")))
                    .toCompletableFuture().get(15, TimeUnit.SECONDS).getContentAsString());
            assertNotNull(request.get());
            assertTrue(request.get().has("enable_thinking"));
            assertTrue(request.get().get("enable_thinking").isBoolean());
            assertEquals(thinking, request.get().get("enable_thinking").asBoolean());
        } finally { server.stop(0); }
    }
}
