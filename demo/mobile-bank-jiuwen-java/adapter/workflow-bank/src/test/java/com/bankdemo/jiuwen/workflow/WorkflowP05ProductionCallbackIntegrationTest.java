package com.bankdemo.jiuwen.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class WorkflowP05ProductionCallbackIntegrationTest {
    @org.junit.jupiter.api.io.TempDir
    Path temp;

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void solutionExtensionsMatchTheSourceBuild() throws Exception {
        assertLockedSdk(classJar("com.openjiuwen.agents.intent.api.IntentSuite"), "agent-core-ext-intent-suite-");
        assertLockedSdk(classJar("com.openjiuwen.agents.toolguardrail.audit.GuardrailDecision"),
                "agent-core-ext-tool-guardrail-");
        assertLockedSdk(classJar("com.openjiuwen.service.spec.ext.skill.SkillDirectoryBridge"),
                "agent-service-spec-ext-");
    }

    private static Path classJar(String name) throws Exception {
        return Path.of(Class.forName(name, false, WorkflowP05ProductionCallbackIntegrationTest.class.getClassLoader())
                .getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    @Test
    void localCoreHttpCompletionRunsThroughChatRootAndWritesCorrelatedJournal() throws Exception {
        String evidenceDirectory = System.getProperty("p05.production.evidence");
        Path evidence = evidenceDirectory == null ? temp : Path.of(evidenceDirectory);
        Files.createDirectories(evidence);
        Path journalDir = evidence.resolve("journal");
        Path dataDir = evidence.resolve("bank-data");
        Files.createDirectories(journalDir);
        Files.createDirectories(dataDir);
        Path accountDir = evidence.resolve("account-db");
        Files.createDirectories(accountDir);
        Path accountDb = AccountTestDatabase.seed(accountDir, "20500.00");
        AccountTestDatabase.install(accountDb);

        AtomicInteger modelCalls = new AtomicInteger();
        AtomicInteger sessionEvents = new AtomicInteger();
        CopyOnWriteArrayList<Long> serverResponseStartMs = new CopyOnWriteArrayList<>();
        HttpServer peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        peer.createContext("/", exchange -> {
            byte[] requestBytes = exchange.getRequestBody().readAllBytes();
            String path = exchange.getRequestURI().getPath();
            String response;
            String contentType = "application/json";
            int status = 200;
            if (path.endsWith("/chat/completions")) {
                int call = modelCalls.incrementAndGet();
                serverResponseStartMs.add(System.currentTimeMillis());
                Map<String, Object> message = call == 1
                        ? Map.of("role", "assistant", "content", "", "tool_calls", List.of(
                                Map.of("id", "p05-balance-1", "type", "function",
                                        "function", Map.of("name", "run_balance_workflow", "arguments", "{}"))))
                        : Map.of("role", "assistant", "content", "余额工具已返回");
                response = JSON.writeValueAsString(Map.of("id", "p05-local-model", "object", "chat.completion",
                        "model", "p05-local", "created", 1,
                        "choices", List.of(Map.of("index", 0, "message", message,
                                "finish_reason", call == 1 ? "tool_calls" : "stop")),
                        "usage", Map.of("prompt_tokens", 3, "completion_tokens", 2, "total_tokens", 5)));
            } else if (path.equals("/api/v1/sessions/events")) {
                sessionEvents.incrementAndGet();
                JsonNode event = JSON.readTree(requestBytes);
                response = JSON.writeValueAsString(Map.of("code", "SESSION_EVENT_ACCEPTED", "data",
                        Map.of("event_id", event.path("event_id").asText(), "ingest_status", "ACCEPTED")));
            } else if (path.endsWith("/metrics")) {
                contentType = "application/x-protobuf";
                response = "";
            } else {
                try { response = GraphReplies.reply(path, requestBytes, 200).body(); }
                catch (Exception invalid) { throw new java.io.IOException(invalid); }
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(status, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            } finally {
                exchange.close();
            }
        });
        peer.start();
        String base = "http://127.0.0.1:" + peer.getAddress().getPort();

        AtomicInteger traceExports = new AtomicInteger();
        SpanExporter exporter = new SpanExporter() {
            @Override public CompletableResultCode export(Collection<SpanData> spans) {
                traceExports.addAndGet(spans.size());
                return CompletableResultCode.ofSuccess();
            }
            @Override public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
            @Override public CompletableResultCode shutdown() { return CompletableResultCode.ofSuccess(); }
        };
        ObservedGraphTracer traceTracer = ObservedGraphTracer.withExporter(exporter,
                WorkflowBankApplication.PRODUCER, 1.0);

        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("p05-local-integration", Map.of(
                "workflow.bank.execution-mode", "agent",
                "workflow.bank.genai-metrics.enabled", "true",
                "workflow.bank.native-metrics.enabled", "false",
                "workflow.bank.token-qualification.enabled", "false",
                "bank.genai-metrics.source-version", "GENAI_MODEL_V1",
                "bank.genai-metrics.endpoint", base + "/v1/metrics",
                "bank.genai-metrics.system-key", WorkflowBankApplication.SYSTEM_KEY,
                "bank.genai-metrics.service-name", WorkflowBankApplication.PRODUCER,
                "bank.genai-metrics.producer-id", "p05-local-core-http")));

        WorkflowGenAiOwner owner = new WorkflowGenAiOwner(environment, Optional.empty());
        WorkflowBankChatController bank = null;
        try {
            bank = new WorkflowBankChatController(true, "p05-local-candidate", base,
                    "fixture-ingest-token", dataDir.toString(),
                    "", 1.0, "agent",
                    base + "/v1", "fixture-model-key", "p05-local", journalDir.toString(),
                    "", "", false, Optional.of(owner));
            ReflectionTestUtils.setField(bank, "graphTracer", traceTracer);

            ResponseEntity<?> response = bank.chat("p05-core-http-session",
                    Map.of("message", "查询余额"), new MockHttpServletRequest());
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            assertThat(response.getBody()).isInstanceOf(SseEmitter.class);

            long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            Path rootTerminal;
            Path timeline;
            while (true) {
                try (var paths = Files.walk(journalDir)) {
                    rootTerminal = paths.filter(p -> p.getFileName().toString().equals("root-terminal.json"))
                            .findFirst().orElse(null);
                }
                if (rootTerminal != null && Files.exists(rootTerminal.resolveSibling("timeline.json"))) {
                    timeline = rootTerminal.resolveSibling("timeline.json");
                    break;
                }
                if (System.nanoTime() >= deadline) throw new AssertionError("P05 journal not written; modelCalls=" + modelCalls.get());
                Thread.sleep(20);
            }

            JsonNode turnTimeline = JSON.readTree(Files.readString(timeline));
            JsonNode turn = turnTimeline.path("turns").get(0);
            JsonNode attempts = turn.path("attempts");
            JsonNode terminal = JSON.readTree(Files.readString(rootTerminal)).path("events").get(0);
            assertThat(modelCalls.get()).isEqualTo(2);
            assertThat(attempts).as("meter observations (request-bound / exchanges): %s",
                    owner.modelObservations().stream()
                            .map(observation -> (observation.call().p05Request() != null) + "/"
                                    + observation.providerExchanges().size()).toList()).hasSize(2);
            assertThat(turn.path("session_id").asText()).isEqualTo("p05-core-http-session");
            assertThat(turn.path("turn_id").asText()).isNotBlank();
            assertThat(turn.path("request_id").asText()).isNotBlank();
            assertThat(turn.path("trace_id").asText()).matches("[0-9a-f]{32}");
            assertThat(terminal.path("session_id").asText()).isEqualTo(turn.path("session_id").asText());
            assertThat(terminal.path("turn_id").asText()).isEqualTo(turn.path("turn_id").asText());
            assertThat(terminal.path("request_id").asText()).isEqualTo(turn.path("request_id").asText());
            assertThat(terminal.path("trace_id").asText()).isEqualTo(turn.path("trace_id").asText());

            List<Long> ends = new ArrayList<>();
            List<String> attemptIds = new ArrayList<>();
            for (int i = 0; i < attempts.size(); i++) {
                JsonNode attempt = attempts.get(i);
                long endMs = attempt.path("model_stream_end").path("at_ms").asLong();
                String attemptId = attempt.path("attempt_id").asText();
                assertThat(attemptId).isNotBlank();
                assertThat(endMs).isGreaterThanOrEqualTo(serverResponseStartMs.get(i));
                assertThat(attempt.path("model_stream_end").path("duration_nanos").asLong()).isPositive();
                ends.add(endMs);
                attemptIds.add(attemptId);
            }
            assertThat(attemptIds).doesNotHaveDuplicates();
            assertThat(terminal.path("attempt_id").asText()).isEqualTo(attemptIds.get(attemptIds.size() - 1));

            Class<?> captureClass = Class.forName("com.bankdemo.jiuwen.result.BankBusinessResultCapture");
            Path captureJar = Path.of(captureClass.getProtectionDomain().getCodeSource().getLocation().toURI());
            assertReactorJar(captureJar, "business-result");
            assertArtifactFingerprint(captureJar);
            Class<?> identityClass = Class.forName(
                    "com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputExecutionIdentity");
            Path extJar = Path.of(identityClass.getProtectionDomain().getCodeSource().getLocation().toURI());
            assertLockedSdk(extJar, "agent-service-adapters-agentcore-ext-");
            assertArtifactFingerprint(extJar);
            Class<?> coreClient = Class.forName("com.openjiuwen.core.foundation.llm.modelclients.OpenAIModelClient");
            Path coreJar = Path.of(coreClient.getProtectionDomain().getCodeSource().getLocation().toURI());
            assertLockedSdk(coreJar, "agent-core-java-");
            assertArtifactFingerprint(coreJar);
            Class<?> meterClass = Class.forName("com.bankdemo.jiuwen.result.meter.GenAiModelMeter");
            Path genAiJar = Path.of(meterClass.getProtectionDomain().getCodeSource().getLocation().toURI());
            assertReactorJar(genAiJar, "genai-metrics");
            assertArtifactFingerprint(genAiJar);
            Class<?> requestDto = Class.forName("com.openjiuwen.service.spec.dto.ServeRequest");
            Path specJar = Path.of(requestDto.getProtectionDomain().getCodeSource().getLocation().toURI());
            assertLockedSdk(specJar, "agent-service-spec-0.1.5-");
            assertArtifactFingerprint(specJar);

            bank.shutdownTracer();
            bank = null;
            owner.forceFlush().join(5, TimeUnit.SECONDS);
            owner.close();
            long closeDeadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (sessionEvents.get() == 0 && System.nanoTime() < closeDeadline) Thread.sleep(10);
            assertThat(sessionEvents.get()).isPositive();
            assertThat(traceExports.get()).isPositive();

            JSON.writeValue(evidence.resolve("production-callback-receipt.json").toFile(), Map.ofEntries(
                    Map.entry("status", "PASS"), Map.entry("session_id", turn.path("session_id").asText()),
                    Map.entry("turn_id", turn.path("turn_id").asText()),
                    Map.entry("request_id", turn.path("request_id").asText()),
                    Map.entry("trace_id", turn.path("trace_id").asText()), Map.entry("attempt_ids", attemptIds),
                    Map.entry("model_stream_end_at_ms", ends),
                    Map.entry("server_response_start_at_ms", serverResponseStartMs),
                    Map.entry("model_http_requests", modelCalls.get()),
                    Map.entry("accepted_session_events", sessionEvents.get()),
                    Map.entry("trace_exports", traceExports.get()),
                    Map.entry("business_result_jar_sha256", sha256(captureJar)),
                    Map.entry("h02_ext_jar_sha256", sha256(extJar)),
                    Map.entry("core_jar_sha256", sha256(coreJar)),
                    Map.entry("genai_jar_sha256", sha256(genAiJar)),
                    Map.entry("spec_jar_sha256", sha256(specJar))));
        } finally {
            if (bank != null) bank.shutdownTracer();
            owner.close();
            AccountTestDatabase.clear();
            peer.stop(0);
        }
    }

    static void assertReactorJar(Path jar, String module) throws Exception {
        Path base = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
        Path target = base.resolve("../" + module + "/target").normalize();
        assertThat(jar.toRealPath()).isEqualTo(target.resolve(module + "-"
                + System.getProperty("bank.revision") + ".jar").toRealPath());
    }

    private static void assertLockedSdk(Path jar, String artifactPrefix) throws Exception {
        Path base = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
        Path lock = base.resolve("../owned-sdk/wp7/sources.json").normalize();
        Path repository = Path.of(System.getProperty("bank.repository"));
        JsonNode receipt = JSON.readTree(repository.resolve("wp7-sdk.json").toFile());
        assertThat(receipt.path("sources").asText()).isEqualToIgnoringCase(sha256(lock));
        assertThat(jar.toRealPath()).startsWith(repository.resolve("com/openjiuwen").toRealPath());
        String name = jar.getFileName().toString();
        assertThat(name).startsWith(artifactPrefix);
        String expected = receipt.path("jars").path(name).asText();
        assertThat(expected).as("SDK source build entry for %s", name).matches("[0-9a-f]{64}");
        assertThat(sha256(jar)).isEqualToIgnoringCase(expected);
    }

    private static void assertArtifactFingerprint(Path jar) throws Exception {
        String manifest = System.getProperty("p05.production.artifact-lock");
        if (manifest == null) {
            return;
        }
        JsonNode expected = JSON.readTree(Files.readString(Path.of(manifest))).path(jar.getFileName().toString());
        assertThat(expected.isTextual()).as("fingerprint for %s", jar.getFileName()).isTrue();
        assertThat(sha256(jar)).isEqualTo(expected.asText());
    }

    private static String sha256(Path path) throws Exception {
        return java.util.HexFormat.of().withUpperCase().formatHex(
                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }
}
