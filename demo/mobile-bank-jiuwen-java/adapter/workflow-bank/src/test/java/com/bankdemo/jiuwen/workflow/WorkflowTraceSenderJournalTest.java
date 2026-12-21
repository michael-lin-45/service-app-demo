/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkflowTraceSenderJournalTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SOURCE = "MANAGED_GRPC_UNARY_OTLP_TRACE_RESPONSE";

    @TempDir
    Path temporary;

    @Test
    void restartedSenderUsesFreshJournalAndPreservesPreviousEvidence() throws IOException {
        Path oldJournal = Files.createTempDirectory(temporary, "trace-sender.").resolve("trace-sender.jsonl");
        new WorkflowTraceSenderJournal(oldJournal, "first", "DEMO");
        Files.writeString(oldJournal, "first run");
        org.junit.jupiter.api.Assertions.assertThrows(java.nio.file.FileAlreadyExistsException.class,
                () -> new WorkflowTraceSenderJournal(oldJournal, "second", "DEMO"));
        Path nextJournal = Files.createTempDirectory(temporary, "trace-sender.").resolve("trace-sender.jsonl");
        new WorkflowTraceSenderJournal(nextJournal, "second", "DEMO");
        assertEquals("first run", Files.readString(oldJournal));
        assertEquals(0L, Files.size(nextJournal));
    }

    private record Leg(String name, byte[] body, Status status, String outcome, int code, Long rejected, Boolean warning) { }

    @Test
    void recordsActualUnaryRepliesAndFailsClosedOnMissingOrMalformedMessage() throws Exception {
        String output = System.getProperty("d97.probe.dir");
        Path run = output == null ? temporary : Path.of(output);
        Files.createDirectories(run);
        var legs = List.of(
                new Leg("clean", new byte[0], Status.OK, "ACKNOWLEDGED", 0, 0L, false),
                new Leg("empty-partial", new byte[] {10, 0}, Status.OK, "ACKNOWLEDGED", 0, 0L, false),
                new Leg("warning", new byte[] {10, 3, 18, 1, 87}, Status.OK, "ACKNOWLEDGED", 0, 0L, true),
                new Leg("partial", new byte[] {10, 2, 8, 1}, Status.OK, "PARTIAL_REJECTION", 0, 1L, false),
                new Leg("malformed", new byte[] {10, 2, 8}, Status.OK, "MALFORMED_RESPONSE", 0, null, null),
                new Leg("no-message", null, Status.OK, "GRPC_ERROR", 1, null, null),
                new Leg("failure", null, Status.INVALID_ARGUMENT, "GRPC_ERROR", 3, null, null));
        var active = new AtomicReference<Leg>();
        var received = new AtomicReference<byte[]>();
        var method = MethodDescriptor.<byte[], byte[]>newBuilder()
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName("opentelemetry.proto.collector.trace.v1.TraceService/Export")
                .setRequestMarshaller(new RawMessage())
                .setResponseMarshaller(new RawMessage())
                .build();
        var service = ServerServiceDefinition.builder(method.getServiceName())
                .addMethod(method, (call, headers) -> receive(call, active.get(), received))
                .build();
        var server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(service).build().start();
        String peer = "http://127.0.0.1:" + server.getPort();
        var peerObservations = new ArrayList<Map<String, Object>>();
        try {
            for (Leg leg : legs) {
                active.set(leg);
                received.set(null);
                Path journalPath = run.resolve(leg.name() + ".jsonl");
                var journal = new WorkflowTraceSenderJournal(journalPath, "d97-sender-loopback", "private-test");
                String trace;
                String spanId;
                try (var tracer = ObservedGraphTracer.open(peer, "d97-sender-loopback", 1.0, journal)) {
                    var span = tracer.inputSpan("synthetic-" + leg.name());
                    trace = span.getSpanContext().getTraceId();
                    spanId = span.getSpanContext().getSpanId();
                    span.end();
                }
                byte[] request = received.get();
                assertNotNull(request, leg.name());
                if (output != null) {
                    Files.write(run.resolve(leg.name() + ".request.pb"), request);
                }
                List<String> lines = Files.readAllLines(journalPath);
                assertEquals(3, lines.size(), leg.name() + " " + lines);
                JsonNode send = JSON.readTree(lines.get(0));
                JsonNode response = JSON.readTree(lines.get(1));
                JsonNode close = JSON.readTree(lines.get(2));
                assertEquals("SEND", send.get("event").asText());
                assertEquals("SENDER_CLOSED", close.get("event").asText());
                assertEquals(1L, send.get("batch").asLong());
                assertEquals(1L, response.get("batch").asLong());
                assertEquals(1, response.get("transportAttempt").asInt());
                assertEquals("d97-sender-loopback", response.get("runId").asText());
                assertEquals("private-test", response.get("scope").asText());
                assertEquals(ProcessHandle.current().pid(), response.get("bankPid").asLong());
                assertEquals(peer, response.get("peer").asText());
                assertEquals(hash(request), response.get("requestSha256").asText());
                assertEquals(leg.outcome(), response.get("event").asText(), leg.name());
                assertEquals(leg.code(), response.get("code").asInt(), leg.name());
                assertEquals(leg.body() == null ? null : hash(leg.body()), response.get("responseSha256").asText(null));
                assertEquals(leg.rejected(), response.get("rejectedSpans").isNull() ? null : response.get("rejectedSpans").asLong());
                assertEquals(leg.warning(), response.get("responseWarning").isNull() ? null : response.get("responseWarning").asBoolean());
                assertEquals(leg.rejected() == null ? null : SOURCE, response.get("responseDecodeSource").asText(null));
                assertTrue(trace.matches("[0-9a-f]{32}"));
                peerObservations.add(Map.of("leg", leg.name(), "peerStatus", leg.status().getCode().value(),
                        "peerReplyHex", leg.body() == null ? "NO_MESSAGE" : HexFormat.of().formatHex(leg.body()),
                        "trace", trace, "span", spanId, "requestSha256", hash(request), "requestBytes", request.length));
            }
            Files.writeString(run.resolve("peer-observations.json"), JSON.writeValueAsString(peerObservations));
        } finally {
            server.shutdownNow();
            assertTrue(server.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static ServerCall.Listener<byte[]> receive(ServerCall<byte[], byte[]> call, Leg leg,
            AtomicReference<byte[]> received) {
        call.request(1);
        return new ServerCall.Listener<>() {
            @Override
            public void onMessage(byte[] request) {
                received.set(request);
            }

            @Override
            public void onHalfClose() {
                if (leg.status().isOk()) {
                    call.sendHeaders(new Metadata());
                    if (leg.body() != null) {
                        call.sendMessage(leg.body());
                    }
                }
                call.close(leg.status(), new Metadata());
            }
        };
    }

    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static final class RawMessage implements MethodDescriptor.Marshaller<byte[]> {
        @Override
        public InputStream stream(byte[] bytes) {
            return new ByteArrayInputStream(bytes);
        }

        @Override
        public byte[] parse(InputStream input) {
            try {
                return input.readAllBytes();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }
}
