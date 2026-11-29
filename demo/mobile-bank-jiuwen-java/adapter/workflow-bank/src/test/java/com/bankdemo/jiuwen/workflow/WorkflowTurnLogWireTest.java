package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputTurnBoundaryFactory;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.SessionEventOutbox;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.SessionEventTransport;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.context.Context;
import io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowTurnLogWireTest {
    @TempDir Path temporary;

    @Test void actualSdkWireSeparatesSeverityNumberFromTextAndPreservesEventName() throws Exception {
        var queue = new LinkedBlockingQueue<Map<String, Object>>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/logs", exchange -> {
            queue.add(Map.of("bytes", exchange.getRequestBody().readAllBytes(),
                    "contentType", String.valueOf(exchange.getRequestHeaders().getFirst("Content-Type")),
                    "contentEncoding", String.valueOf(exchange.getRequestHeaders().getFirst("Content-Encoding"))));
            exchange.getResponseHeaders().set("Content-Type", "application/x-protobuf");
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try (var traces = SdkTracerProvider.builder().build();
             var logs = SdkLoggerProvider.builder().setResource(Resource.create(Attributes.of(
                     AttributeKey.stringKey("service.name"), WorkflowBankApplication.PRODUCER)))
                     .addLogRecordProcessor(SimpleLogRecordProcessor.create(OtlpHttpLogRecordExporter.builder()
                             .setEndpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/logs").build())).build();
             var outbox = new SessionEventOutbox(temporary.resolve("wire-outbox.db"), WorkflowBankApplication.PRODUCER,
                     (id, producer, body) -> new SessionEventTransport.DeliveryReceipt(
                             SessionEventTransport.Disposition.ACCEPTED, id, null),
                     Clock.systemUTC(), Duration.ZERO, Duration.ZERO)) {
            var root = traces.get("wire-test").spanBuilder("workflow.input").startSpan();
            try {
                var input = WorkflowInputBoundary.openOwned(WorkflowBankChatController.inputFactory(true, outbox),
                        WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER, "swireprobe1127",
                        "local SDK wire probe", OwnedSpanContexts.with(Context.root(), root), root);
                var request = input.request();
                String requestId = UUID.randomUUID().toString();
                var execution = request.inputExecution();
                // Reproduce the pre-fix SDK builder chain, with the same real owned input identities.
                logs.get("bank-workflow.turn").logRecordBuilder().setContext(OwnedSpanContexts.with(Context.root(), root))
                        .setTimestamp(Instant.now()).setSeverity(Severity.ERROR).setEventName("workflow.turn.failed")
                        .setBody("workflow.turn.failed").setAttribute("turn.id", request.inputTurnId())
                        .setAttribute("request.id", requestId).setAttribute("session.id", request.sessionId())
                        .setAttribute("system.key", request.systemKey()).setAttribute("producer", request.producer())
                        .setAttribute("bank.input.execution.id", execution.executionId())
                        .setAttribute("bank.input.execution.version", InputTurnBoundaryFactory.INPUT_EXECUTION_VERSION)
                        .setAttribute("bank.input.execution.source_mode", InputTurnBoundaryFactory.INPUT_EXECUTION_SOURCE_MODE).emit();
                logs.forceFlush().join(5, TimeUnit.SECONDS);
                var legacy = receive(queue, "legacy-error");
                assertEquals(17, legacy.getSeverityNumberValue());
                assertEquals("", legacy.getSeverityText());
                assertEquals("workflow.turn.failed", legacy.getEventName());

                var observer = new WorkflowTurnLog(logs, WorkflowBankApplication.PRODUCER);
                observer.failed(root, request, requestId);
                logs.forceFlush().join(5, TimeUnit.SECONDS);
                var fixed = receive(queue, "fixed-error");
                assertEquals(17, fixed.getSeverityNumberValue());
                assertEquals("ERROR", fixed.getSeverityText());
                assertEquals("workflow.turn.failed", fixed.getEventName());
                assertEquals(legacy.getAttributesList().stream().collect(java.util.stream.Collectors.toMap(
                                a -> a.getKey(), a -> a.getValue())),
                        fixed.getAttributesList().stream().collect(java.util.stream.Collectors.toMap(
                                a -> a.getKey(), a -> a.getValue())));
                assertEquals(legacy.getTraceId(), fixed.getTraceId());
                assertEquals(legacy.getSpanId(), fixed.getSpanId());
                assertEquals(8, fixed.getAttributesCount());

                observer.observed(root, request, requestId);
                logs.forceFlush().join(5, TimeUnit.SECONDS);
                var info = receive(queue, "fixed-info");
                assertEquals(9, info.getSeverityNumberValue());
                assertEquals("INFO", info.getSeverityText());
                assertEquals("workflow.turn.observed", info.getEventName());
            } finally { root.end(); }
        } finally { server.stop(0); }
    }

    private io.opentelemetry.proto.logs.v1.LogRecord receive(LinkedBlockingQueue<Map<String, Object>> queue,
            String name) throws Exception {
        var wire = queue.poll(5, TimeUnit.SECONDS);
        assertNotNull(wire);
        byte[] bytes = (byte[]) wire.get("bytes");
        String target = System.getProperty("workflow.wire.artifact");
        if (target != null) {
            Files.createDirectories(Path.of(target));
            Path binary = Path.of(target, name + ".protobuf.bin");
            Files.write(binary, bytes);
            var metadata = Map.of("path", binary.toAbsolutePath().toString(), "sha256",
                    java.util.HexFormat.of().withUpperCase().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)),
                    "contentType", wire.get("contentType"), "contentEncoding", wire.get("contentEncoding"),
                    "sdkVersion", "1.64.0", "emitter", name.startsWith("legacy")
                            ? "SDK builder reproducing pre-fix chain" : "actual WorkflowTurnLog");
            Files.writeString(Path.of(target, name + ".json"), new com.fasterxml.jackson.databind.ObjectMapper()
                    .writerWithDefaultPrettyPrinter().writeValueAsString(metadata));
        }
        return ExportLogsServiceRequest.parseFrom(bytes).getResourceLogs(0).getScopeLogs(0).getLogRecords(0);
    }
}
