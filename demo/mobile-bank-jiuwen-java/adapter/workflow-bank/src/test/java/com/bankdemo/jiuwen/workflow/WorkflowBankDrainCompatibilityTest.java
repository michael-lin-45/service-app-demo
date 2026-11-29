package com.bankdemo.jiuwen.workflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

class WorkflowBankDrainCompatibilityTest {
    private static final String TOKEN = "isolated-drain-test-token-at-least-32";

    @TempDir Path temporary;

    @ParameterizedTest
    @ValueSource(strings = {
            "off-normal", "on-normal", "off-interrupted", "on-interrupted",
            "off-write", "on-write", "off-no-control", "on-no-control",
            "on-unregistered", "on-agent"
    })
    void exercisesActualControllerWithIsolatedEnvironment(String scenario) throws Exception {
        var bin = Path.of(System.getProperty("java.home"), "bin");
        var java = Files.exists(bin.resolve("java.exe")) ? bin.resolve("java.exe") : bin.resolve("java");
        var log = temporary.resolve("probe.log");
        var args = temporary.resolve("classpath.args");
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Files.writeString(args, "-cp\n\"" + classpath.replace("\\", "\\\\").replace("\"", "\\\"") + "\"\n");
        var process = new ProcessBuilder(java.toString(), "@" + args,
                Probe.class.getName(), scenario, temporary.toString());
        var environment = process.environment();
        environment.keySet().removeIf(name -> name.startsWith("WORKFLOW_BANK_DRAIN_")
                || name.startsWith("WORKFLOW_BANK_TRACE_SENDER_") || name.equals("WORKFLOW_BANK_ACCOUNT_DB"));
        if (!scenario.endsWith("no-control")) {
            environment.put("WORKFLOW_BANK_DRAIN_TOKEN", TOKEN);
            environment.put("WORKFLOW_BANK_TRACE_SENDER_RUN", "r4-drain-" + scenario);
            environment.put("WORKFLOW_BANK_TRACE_SENDER_SCOPE", "NATIVE");
            environment.put("WORKFLOW_BANK_TRACE_SENDER_JOURNAL", temporary.resolve("sender.jsonl").toString());
            environment.put("WORKFLOW_BANK_DRAIN_TIMEOUT_MS", "9000");
        }
        if (scenario.startsWith("on-")) {
            environment.put("WORKFLOW_BANK_DRAIN_SESSION_DISPATCH", "true");
        } else if (!scenario.endsWith("no-control")) {
            environment.put("WORKFLOW_BANK_DRAIN_SESSION_DISPATCH", "false");
        }
        var child = process.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(30, TimeUnit.SECONDS), "Probe timed out for " + scenario);
            assertEquals(0, child.exitValue(), () -> readLog(log));
            assertTrue(readLog(log).contains("PASS " + scenario));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    private static String readLog(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    public static class Probe {
        public static void main(String[] args) throws Exception {
            String scenario = args[0];
            Path root = Path.of(args[1]);
            boolean dispatch = scenario.startsWith("on-");
            AtomicInteger requests = new AtomicInteger();
            HttpServer peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            peer.createContext("/", exchange -> {
                requests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
            });
            peer.start();
            try {
                String base = "http://127.0.0.1:" + peer.getAddress().getPort();
                Path data = root.resolve("data");
                Path receipt = root.resolve("workflow-bank-stop-receipt.json");
                String expectedError = switch (scenario) {
                    case "on-no-control" -> "WORKFLOW_DRAIN_SESSION_DISPATCH_REQUIRES_CONTROL";
                    case "on-unregistered", "on-agent" -> "WORKFLOW_DRAIN_SESSION_DISPATCH_MODE_INVALID";
                    default -> null;
                };
                if (expectedError != null) {
                    var failure = assertThrows(IllegalArgumentException.class, () -> controller(data, base,
                            !scenario.equals("on-unregistered"), scenario.equals("on-agent") ? "agent" : "deterministic"));
                    assertEquals(expectedError, failure.getMessage());
                    assertFalse(Files.exists(data));
                } else {
                    var bank = controller(data, base, true, "deterministic");
                    try {
                        switch (scenario.substring(scenario.indexOf('-') + 1)) {
                            case "no-control" -> assertEquals(404, stop(bank).getStatusCode().value());
                            case "normal" -> normal(bank, receipt, dispatch);
                            case "interrupted" -> interrupted(bank, receipt, dispatch);
                            case "write" -> writeFailure(bank, receipt, dispatch);
                            default -> throw new AssertionError(scenario);
                        }
                    } finally {
                        bank.shutdownTracer();
                    }
                    try (var database = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("wf-session-events.db"));
                         var statement = database.createStatement();
                         var rows = statement.executeQuery("SELECT COUNT(*), COALESCE(SUM(attempt), 0) FROM session_event_outbox")) {
                        assertTrue(rows.next());
                        assertEquals(0, rows.getInt(1));
                        assertEquals(0, rows.getInt(2));
                    }
                }
                assertEquals(0, requests.get());
            } finally {
                peer.stop(0);
            }
            System.out.println("PASS " + scenario + " actualHttp=0 outboxRowsOrClaims=0");
        }

        private static WorkflowBankChatController controller(Path data, String base, boolean registered,
                                                             String mode) throws Exception {
            return new WorkflowBankChatController(registered, "r4-test", base, "fixture-ingest", data.toString(),
                    "", 1.0, mode, base, "fixture-key", "fixture-model", "", "", "");
        }

        private static void normal(WorkflowBankChatController bank, Path receipt, boolean dispatch) throws Exception {
            var denied = new MockHttpServletRequest();
            denied.setRemoteAddr("127.0.0.1");
            denied.addHeader("X-Workflow-Drain-Token", "wrong");
            assertEquals(403, bank.drain(denied).getStatusCode().value());
            assertFalse(Files.exists(receipt));
            var threads = Executors.newFixedThreadPool(2);
            try {
                var first = threads.submit(() -> stop(bank));
                var second = threads.submit(() -> stop(bank));
                var result = first.get(5, TimeUnit.SECONDS);
                assertNormalReceipt(result, receipt, dispatch);
                assertEquals(result, second.get(5, TimeUnit.SECONDS));
                String raw = Files.readString(receipt);
                assertEquals(result, stop(bank));
                assertEquals(raw, Files.readString(receipt));
            } finally {
                threads.shutdownNow();
            }
        }

        private static void interrupted(WorkflowBankChatController bank, Path receipt, boolean dispatch) throws Exception {
            var gate = (WorkflowAdmissionGate) ReflectionTestUtils.getField(bank, "admission");
            assertNotNull(gate);
            var running = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            assertEquals(WorkflowAdmissionGate.Admission.ACCEPTED,
                    gate.submit(new WorkflowAdmissionGate.Input("held-input", "a".repeat(64)), () -> {
                        running.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }, () -> false));
            var first = new FutureTask<>(() -> {
                var response = stop(bank);
                assertTrue(Thread.currentThread().isInterrupted());
                return response;
            });
            var caller = new Thread(first, "stop-interruption-test");
            try {
                assertTrue(running.await(5, TimeUnit.SECONDS));
                caller.start();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (caller.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertEquals(Thread.State.TIMED_WAITING, caller.getState());
                assertEquals(WorkflowAdmissionGate.State.DRAINING, gate.snapshot().state());
                caller.interrupt();
                var failure = first.get(5, TimeUnit.SECONDS);
                assertError(failure, "WORKFLOW_DRAIN_INTERRUPTED");
                assertFalse(Files.exists(receipt));
                release.countDown();
                assertRetry(bank, receipt, dispatch, failure);
            } finally {
                release.countDown();
                if (caller.isAlive()) {
                    caller.interrupt();
                    caller.join(5_000);
                }
            }
        }

        private static void writeFailure(WorkflowBankChatController bank, Path receipt, boolean dispatch) throws Exception {
            Files.createDirectory(receipt);
            var failure = stop(bank);
            assertError(failure, "WORKFLOW_DRAIN_RECEIPT_UNAVAILABLE");
            Files.delete(receipt);
            assertRetry(bank, receipt, dispatch, failure);
        }

        private static void assertRetry(WorkflowBankChatController bank, Path receipt, boolean dispatch,
                                        ResponseEntity<?> failure) {
            var retry = stop(bank);
            if (dispatch) {
                assertEquals(failure, retry);
                assertFalse(Files.exists(receipt));
            } else {
                assertNormalReceipt(retry, receipt, false);
                assertEquals(retry, stop(bank));
            }
        }

        private static void assertNormalReceipt(ResponseEntity<?> response, Path receipt, boolean dispatch) {
            assertEquals(503, response.getStatusCode().value());
            var body = (Map<?, ?>) response.getBody();
            assertEquals("NOT_PROVEN", body.get("status"));
            assertEquals(dispatch, body.containsKey("sessionDispatch"));
            assertTrue(Files.isRegularFile(receipt));
        }

        private static void assertError(ResponseEntity<?> response, String reason) {
            assertEquals(503, response.getStatusCode().value());
            assertEquals(Map.of("reason", reason), response.getBody());
        }

        private static ResponseEntity<?> stop(WorkflowBankChatController bank) {
            var request = new MockHttpServletRequest();
            request.setRemoteAddr("127.0.0.1");
            request.addHeader("X-Workflow-Drain-Token", TOKEN);
            return bank.drain(request);
        }
    }
}
