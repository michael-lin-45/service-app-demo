/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WF-05/WF-16 module contract (deterministic leg): fixed server identity, badge field
 * exactly system_key, client identity overrides ignored, unregistered owner refuses
 * readiness and serving, clean shutdown.
 */
class WorkflowBankRuntimeInfoTest {

    private ConfigurableApplicationContext app;
    @TempDir java.nio.file.Path data;
    private com.sun.net.httpserver.HttpServer peer;
    private final java.util.concurrent.atomic.AtomicInteger modelCalls = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger acceptedEvents = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger peerRequests = new java.util.concurrent.atomic.AtomicInteger();

    @AfterEach
    void tearDown() {
        if (app != null) {
            app.close();
        }
        if (peer != null) peer.stop(0);
        AccountTestDatabase.clear();
    }

    private int boot(boolean ownerRegistered, String... extra) throws Exception {
        peer = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        peer.createContext("/", exchange -> {
            peerRequests.incrementAndGet();
            byte[] body = exchange.getRequestBody().readAllBytes();
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            String path = exchange.getRequestURI().getPath();
            String response;
            if (path.endsWith("chat/completions")) {
                boolean first = modelCalls.incrementAndGet() == 1;
                var message = first ? Map.of("role", "assistant", "content", "", "tool_calls", java.util.List.of(
                        Map.of("id", "b1", "type", "function", "function", Map.of("name", "run_balance_workflow", "arguments", "{}")),
                        Map.of("id", "w1", "type", "function", "function", Map.of("name", "run_wealth_workflow", "arguments", "{\"query\":\"低风险\"}"))))
                        : Map.of("role", "assistant", "content", "invented 999999");
                response = mapper.writeValueAsString(Map.of("id", "local-model", "object", "chat.completion", "model", "owned-model", "created", 1,
                        "choices", java.util.List.of(Map.of("index", 0, "message", message, "finish_reason", first ? "tool_calls" : "stop")),
                        "usage", Map.of("prompt_tokens", 1, "completion_tokens", 1, "total_tokens", 2)));
            } else if (path.equals("/api/v1/sessions/events")) {
                acceptedEvents.incrementAndGet();
                response = "{\"code\":\"SESSION_EVENT_ACCEPTED\",\"data\":{\"event_id\":\"" + mapper.readTree(body).path("event_id").asText() + "\",\"ingest_status\":\"ACCEPTED\"}}";
            } else {
                try { response = GraphReplies.reply(path, body, 200).body(); }
                catch (Exception invalid) { throw new java.io.IOException(invalid); }
            }
            byte[] bytes = response.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        peer.start();
        var arguments = new java.util.ArrayList<>(java.util.List.of("--server.port=0", "--server.address=127.0.0.1",
                        "--spring.main.banner-mode=off", "--logging.level.root=WARN",
                        "--workflow.bank.owner-registered=" + ownerRegistered,
                        "--workflow.bank.data-dir=" + data,
                        "--workflow.bank.platform-base-url=http://127.0.0.1:" + peer.getAddress().getPort(),
                        "--workflow.bank.model.api-base=http://127.0.0.1:" + peer.getAddress().getPort() + "/v1",
                        "--workflow.bank.model.api-key=local-model-fixture",
                        "--workflow.bank.model.name=owned-model",
                        "--workflow.bank.closure-fingerprint=wfdemo-0001"));
        if (java.util.Arrays.stream(extra).noneMatch(argument -> argument.startsWith("--workflow.bank.ingest-token="))) {
            arguments.add("--workflow.bank.ingest-token=local-test-token");
        }
        arguments.addAll(java.util.List.of(extra));
        app = new SpringApplicationBuilder(WorkflowBankApplication.class).run(arguments.toArray(String[]::new));
        return ((WebServerApplicationContext) app).getWebServer().getPort();
    }

    @Test void agentBootStartsWithExplicitLayeredRouting() throws Exception {
        int port = boot(true, "--workflow.bank.execution-mode=agent",
                "--routing.domains.BILL.keywords[0]=余额",
                "--routing.domains.WEALTH.keywords[0]=理财",
                "--routing.intents[0].name=BILL_ACCOUNT_QUERY",
                "--routing.intents[0].domain=BILL",
                "--routing.intents[0].graph-bean=accountBalanceGraph",
                "--routing.intents[0].intent-type=QUERY",
                "--routing.intents[1].name=WEALTH_RECOMMEND",
                "--routing.intents[1].domain=WEALTH",
                "--routing.intents[1].graph-bean=wealthRecommendGraph",
                "--routing.intents[1].intent-type=QUERY");
        assertThat(get(port, "/api/jiuwen/workflow-bank/runtime-info").body())
                .contains("\"execution_mode\":\"agent\"");
        assertThat(modelCalls.get()).isZero();
    }

    @Test void directAgentModeUsesActualModelHttpAndTwoWorkflowTools() throws Exception {
        var db = AccountTestDatabase.seed(data, "20500.00");
        AccountTestDatabase.install(db);
        String expected = AccountTestDatabase.balance(db);
        int port = boot(true, "--workflow.bank.execution-mode=agent",
                "--workflow.bank.layered-routing.enabled=false");
        assertThat(get(port, "/api/jiuwen/workflow-bank/runtime-info").body()).contains("\"execution_mode\":\"agent\"");
        var response = post(port, "/api/jiuwen/workflow-bank/chat?sessionId=agent-http-session",
                "{\"message\":\"查余额和低风险理财\",\"mode\":\"deterministic\"}");
        // 余额认 DB 真源：断言 provider 实际值，并挡住被作废的常量、已下线的总资产段与模型编造数字。
        assertThat(response.body()).contains(expected, "共享理财产品来源当前不可用", "WAITING_SOURCE", "SHARED_PRODUCT_SOURCE_NOT_CONFIGURED",
                "\"type\":\"COMPLETE\"")
                .doesNotContain("999999", "R3", "328650.00", "总资产", "暂无符合条件的产品");
        assertThat(modelCalls.get()).isEqualTo(2);
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + data.resolve("wf-graph-journal.db"));
             var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT COUNT(*) FROM wf_graph_journal")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(3);
        }
    }

    @Test void invalidServerExecutionModeRefusesStartup() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> boot(true, "--workflow.bank.execution-mode=arbitrary"))
                .hasRootCauseMessage("WORKFLOW_EXECUTION_MODE_INVALID");
    }

    @Test
    void publicChatSettlesTheAdmittedInputIntoTheExistingOutbox() throws Exception {
        AccountTestDatabase.install(AccountTestDatabase.seed(data, "20500.00"));
        int port = boot(true);
        var response = post(port, "/api/jiuwen/workflow-bank/chat?sessionId=accepted-http-session",
                "{\"message\":\"查询余额\",\"turnId\":\"untrusted-turn\"}");
        assertThat(response.body()).contains("\"type\":\"COMPLETE\"");
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(3).toNanos();
        while (acceptedEvents.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
        assertThat(acceptedEvents.get()).as("existing platform machine event route must receive the durable terminal").isEqualTo(1);
        var database = data.resolve("wf-session-events.db");
        assertThat(database).exists();
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + database);
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT event_json FROM session_event_outbox")) {
            assertThat(rows.next()).isTrue();
            var event = new com.fasterxml.jackson.databind.ObjectMapper().readTree(rows.getString(1));
            assertThat(event.path("session_id").asText()).isEqualTo("accepted-http-session");
            assertThat(event.path("turn_id").asText()).isNotBlank().isNotEqualTo("untrusted-turn");
            assertThat(event.path("event_type").asText()).isEqualTo("TURN_COMPLETED");
            assertThat(rows.next()).isFalse();
        }
    }

    @Test
    void wealthClarificationTurnEmitsInterruptedSseAndSettlesAsWaitingUser() throws Exception {
        int port = boot(true);
        var response = post(port, "/api/jiuwen/workflow-bank/chat?sessionId=wealth-wait-http-session",
                "{\"message\":\"看看有什么理财产品\"}");
        assertThat(response.body()).contains("\"type\":\"INTERRUPTED\"", "\"question\"", "[DONE]")
                .doesNotContain("\"type\":\"COMPLETE\"");
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(3).toNanos();
        while (acceptedEvents.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
        assertThat(acceptedEvents.get()).isEqualTo(1);
        var database = data.resolve("wf-session-events.db");
        assertThat(database).exists();
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + database);
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT event_json FROM session_event_outbox")) {
            assertThat(rows.next()).isTrue();
            var event = new com.fasterxml.jackson.databind.ObjectMapper().readTree(rows.getString(1));
            assertThat(event.path("session_id").asText()).isEqualTo("wealth-wait-http-session");
            assertThat(event.path("event_type").asText()).isEqualTo("TURN_WAITING_USER");
            assertThat(event.path("status").asText()).isEqualTo("WAITING_USER");
            assertThat(event.path("safe_projection").path("outcome_reason").asText()).isEqualTo("WAITING_USER");
            assertThat(rows.next()).isFalse();
        }
    }

    @Test void missingMessageIsRejectedBeforeOpeningInputBoundary() throws Exception {
        int port = boot(true);
        assertThat(post(port, "/api/jiuwen/workflow-bank/chat", "{}").statusCode()).isEqualTo(400);
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + data.resolve("wf-session-events.db"));
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT COUNT(*) FROM session_event_outbox")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isZero();
        }
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(int port, String path, String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + port + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void runtimeInfoReturnsFixedServerIdentityWithSystemKeyBadge() throws Exception {
        int port = boot(true);
        HttpResponse<String> response = get(port, "/api/jiuwen/workflow-bank/runtime-info");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"system_key\":\"mobile-bank-jiuwen-java\"");
        assertThat(response.body()).contains("\"mode\":\"WORKFLOW_BANK_READ_ONLY\"");
        assertThat(response.body()).contains("\"producer\":\"mobile-bank-jiuwen-java-workflow\"");
        assertThat(response.body()).contains("\"closure_fingerprint\":\"wfdemo-0001\"");
        assertThat(response.body()).contains("\"ready\":true");
        assertThat(response.body()).contains("\"execution_mode\":\"deterministic\"");
        // The badge contract of the original UI: exactly this key, no synonyms.
        assertThat(response.body()).doesNotContain("systemKey");
    }

    @Test
    void unregisteredOwnerRefusesReadinessAndServing() throws Exception {
        int port = boot(false);
        HttpResponse<String> info = get(port, "/api/jiuwen/workflow-bank/runtime-info");
        assertThat(info.body()).contains("\"ready\":false").contains("OWNER_NOT_REGISTERED");

        HttpResponse<String> chat = post(port, "/api/jiuwen/workflow-bank/chat",
                "{\"message\":\"查询余额\"}");
        assertThat(chat.statusCode()).isEqualTo(503);
        assertThat(chat.body()).contains("OWNER_NOT_REGISTERED");
    }

    @Test
    void localDemoBusinessModeServesRealBalanceWithoutRegisteringOrExportingObservation() throws Exception {
        var db = AccountTestDatabase.seed(data, "20500.00");
        AccountTestDatabase.install(db);
        String expected = AccountTestDatabase.balance(db);
        int port = boot(false,
                "--workflow.bank.local-demo.business-enabled=true",
                "--workflow.bank.ingest-token=");

        HttpResponse<String> info = get(port, "/api/jiuwen/workflow-bank/runtime-info");
        assertThat(info.statusCode()).isEqualTo(200);
        assertThat(info.body()).contains("\"ready\":true", "\"ready_reason\":\"local-demo-business\"")
                .contains("\"owner_registered\":false", "\"local_demo_business_enabled\":true")
                .contains("\"trace_enabled\":false", "\"session_outbox_enabled\":true")
                .contains("\"session_delivery_enabled\":false", "\"observation_export_enabled\":false");

        HttpResponse<String> chat = post(port, "/api/jiuwen/workflow-bank/chat?sessionId=local-demo-business-session",
                "{\"message\":\"查询余额\"}");
        assertThat(chat.statusCode()).isEqualTo(200);
        assertThat(chat.body()).contains(expected, "可用余额", "\"type\":\"COMPLETE\"", "[DONE]");
        assertThat(acceptedEvents).hasValue(0);
        assertThat(peerRequests).hasValue(0);
        assertThat(java.nio.file.Files.exists(data.resolve("wf-session-events.db"))).isTrue();
    }

    @Test
    void clientIdentityOverridesAreIgnoredNotHonored() throws Exception {
        var db = AccountTestDatabase.seed(data, "20500.00");
        AccountTestDatabase.install(db);
        String expected = AccountTestDatabase.balance(db);
        int port = boot(true);
        HttpResponse<String> chat = post(port, "/api/jiuwen/workflow-bank/chat",
                "{\"message\":\"查询余额\",\"mode\":\"DEEPAGENT\",\"system\":\"evil\",\"producer\":\"evil\",\"runId\":\"r-1\"}");
        assertThat(chat.statusCode()).isEqualTo(200);
        // Task 7: chat streams SSE; the real graph ran and produced the DB-sourced account overview.
        assertThat(chat.body()).contains(expected).contains("可用余额")
                .doesNotContain("328650.00").doesNotContain("总资产");
        assertThat(chat.body()).contains("\"type\":\"COMPLETE\"").contains("[DONE]");
        assertThat(chat.body()).doesNotContain("evil").doesNotContain("DEEPAGENT").doesNotContain("r-1");
    }

    @Test
    void deepAgentEntryStaysSeparateAndShutdownIsClean() throws Exception {
        int port = boot(true);
        // The original DeepAgent entry lives on another process/port; this service
        // must not expose it.
        HttpResponse<String> legacy = get(port, "/api/bank/chat");
        assertThat(legacy.statusCode()).isEqualTo(404);

        app.close();
        app = null;
        // After a clean close nothing listens on the port anymore.
        HttpResponse<String> after;
        try {
            after = get(port, "/api/jiuwen/workflow-bank/runtime-info");
        } catch (java.io.IOException expected) {
            after = null;
        }
        assertThat(after).isNull();
    }
}
