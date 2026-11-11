package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Opt-in local bank control and bank-owned stop evidence. Does not assert Collector delivery. */
final class WorkflowBankDrain {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOKEN = "WORKFLOW_BANK_DRAIN_TOKEN";
    private static final String SESSION_DISPATCH = "WORKFLOW_BANK_DRAIN_SESSION_DISPATCH";
    private static final Set<String> TERMINALS = Set.of("ACKNOWLEDGED", "PARTIAL_REJECTION",
            "MALFORMED_RESPONSE", "GRPC_ERROR", "TRANSPORT_ERROR", "REQUEST_UNVERIFIED");
    private final byte[] token;
    private final String runId;
    private final String scope;
    private final Path senderJournal;
    private final Path receipt;
    private final Duration timeout;
    private final boolean sessionDispatch;
    private final long bankPid = ProcessHandle.current().pid();

    static boolean enabled() {
        return System.getenv(TOKEN) != null;
    }

    static WorkflowBankDrain fromEnvironment() {
        if (!enabled()) {
            if (Boolean.parseBoolean(System.getenv(SESSION_DISPATCH))) {
                throw new IllegalArgumentException("WORKFLOW_DRAIN_SESSION_DISPATCH_REQUIRES_CONTROL");
            }
            return null;
        }
        return new WorkflowBankDrain();
    }

    private WorkflowBankDrain() {
        String configuredToken = System.getenv(TOKEN);
        runId = required("WORKFLOW_BANK_TRACE_SENDER_RUN");
        scope = required("WORKFLOW_BANK_TRACE_SENDER_SCOPE");
        senderJournal = Path.of(required("WORKFLOW_BANK_TRACE_SENDER_JOURNAL")).normalize();
        if (!senderJournal.isAbsolute() || configuredToken.length() < 32) {
            throw new IllegalArgumentException("WORKFLOW_DRAIN_CONFIG_INVALID");
        }
        receipt = senderJournal.resolveSibling("workflow-bank-stop-receipt.json");
        if (receipt.equals(senderJournal) || Files.exists(receipt)) {
            throw new IllegalArgumentException("WORKFLOW_DRAIN_RECEIPT_PATH_INVALID");
        }
        long millis = Long.parseLong(System.getenv().getOrDefault("WORKFLOW_BANK_DRAIN_TIMEOUT_MS", "10000"));
        if (millis < 20 || millis > 30000) {
            throw new IllegalArgumentException("WORKFLOW_DRAIN_TIMEOUT_INVALID");
        }
        timeout = Duration.ofMillis(millis);
        sessionDispatch = Boolean.parseBoolean(System.getenv(SESSION_DISPATCH));
        token = configuredToken.getBytes(StandardCharsets.UTF_8);
    }

    boolean permits(HttpServletRequest request) {
        if (!Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1").contains(request.getRemoteAddr())) {
            return false;
        }
        String value = request.getHeader("X-Workflow-Drain-Token");
        return value != null && MessageDigest.isEqual(token, value.getBytes(StandardCharsets.UTF_8));
    }

    Duration timeout() {
        return timeout;
    }

    boolean sessionDispatch() {
        return sessionDispatch;
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    Map<String, Object> record(WorkflowAdmissionGate.Snapshot workers, ObservedGraphTracer.CloseResult trace,
                               Map<String, Object> sessionDelivery)
            throws IOException {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("schemaVersion", 1);
        result.put("runId", runId);
        result.put("scope", scope);
        result.put("bankPid", bankPid);
        result.put("observedAtUtc", Instant.now().toString());
        result.put("stoppedAtUtc", workers.sealedAt().toString());
        result.put("workerState", workers.state().name());
        result.put("accepted", workers.accepted());
        result.put("completed", workers.completed());
        result.put("settled", workers.settled());
        var last = workers.lastAccepted();
        result.put("lastAcceptedRequestId", last == null ? null : last.requestId());
        result.put("lastInputSha256", last == null ? null : last.sha256());
        var seal = trace != null && trace.flushed() && trace.shutdown() ? readSeal() : null;
        result.put("senderSeal", seal);
        if (sessionDelivery != null) {
            result.put("sessionDispatch", sessionDelivery);
        }
        boolean stopped = workers.state() == WorkflowAdmissionGate.State.QUIESCED
                && workers.accepted() == workers.settled() && last != null && seal != null;
        result.put("status", stopped ? "QUIESCED" : "NOT_PROVEN");
        Files.writeString(receipt, JSON.writeValueAsString(result) + "\n", StandardOpenOption.CREATE_NEW);
        return result;
    }

    private Map<String, Object> readSeal() throws IOException {
        long size = Files.size(senderJournal);
        if (size == 0 || size > 16 * 1024 * 1024) {
            return null;
        }
        byte[] bytes = Files.readAllBytes(senderJournal);
        String[] rows = new String(bytes, StandardCharsets.UTF_8).split("\n");
        Set<Long> sent = new HashSet<>();
        Set<Long> finished = new HashSet<>();
        for (int i = 0; i < rows.length; i++) {
            JsonNode node = JSON.readTree(rows[i]);
            if (node.path("schemaVersion").asInt() != 1 || !runId.equals(node.path("runId").asText())
                    || !scope.equals(node.path("scope").asText()) || node.path("bankPid").asLong() != bankPid) {
                return null;
            }
            long batch = node.path("batch").asLong();
            String event = node.path("event").asText();
            if (event.equals("SENDER_CLOSED")) {
                return i == rows.length - 1 && batch == sent.size() && !sent.isEmpty() && sent.equals(finished)
                        ? Map.of("journalSha256", sha256(bytes), "batches", sent.size(),
                                "closedAtUtc", node.path("atUtc").asText()) : null;
            }
            if (event.equals("SEND")) {
                if (batch <= 0 || !sent.add(batch)) {
                    return null;
                }
            } else if (!TERMINALS.contains(event) || !sent.contains(batch) || !finished.add(batch)) {
                return null;
            }
        }
        return null;
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("WORKFLOW_DRAIN_CONFIG_INVALID");
        }
        return value;
    }
}
