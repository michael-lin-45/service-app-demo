/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.WireFormat;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientStreamTracer;
import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.opentelemetry.common.ComponentLoader;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporterBuilder;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.common.export.GrpcResponse;
import io.opentelemetry.sdk.common.export.GrpcSender;
import io.opentelemetry.sdk.common.export.GrpcSenderProvider;
import io.opentelemetry.sdk.common.export.MessageWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.slf4j.LoggerFactory;

/** Opt-in D97 transport observations. The driver owns quiescence and final drain evidence. */
final class WorkflowTraceSenderJournal {
    private static final String MANAGED_PROVIDER =
            "io.opentelemetry.exporter.sender.grpc.managedchannel.internal.UpstreamGrpcSenderProvider";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Context.Key<Attempt> ATTEMPT = Context.key("workflow-trace-sender-attempt");

    private final Path path;
    private final String runId;
    private final String scope;
    private final long bankPid = ProcessHandle.current().pid();
    private final AtomicLong nextBatch = new AtomicLong();
    private boolean writeFailed;

    WorkflowTraceSenderJournal(Path path, String runId, String scope) throws IOException {
        if (!path.isAbsolute() || runId == null || runId.isBlank() || scope == null || scope.isBlank()) {
            throw new IllegalArgumentException("WORKFLOW_TRACE_SENDER_JOURNAL_IDENTITY_REQUIRED");
        }
        this.path = path;
        this.runId = runId;
        this.scope = scope;
        Files.createFile(path);
    }

    static WorkflowTraceSenderJournal fromEnvironment() {
        String path = System.getenv("WORKFLOW_BANK_TRACE_SENDER_JOURNAL");
        if (path == null || path.isBlank()) {
            return null;
        }
        try {
            return new WorkflowTraceSenderJournal(Path.of(path), System.getenv("WORKFLOW_BANK_TRACE_SENDER_RUN"),
                    System.getenv("WORKFLOW_BANK_TRACE_SENDER_SCOPE"));
        } catch (IOException failure) {
            throw new IllegalStateException("WORKFLOW_TRACE_SENDER_JOURNAL_OPEN_FAILED", failure);
        }
    }

    @SuppressWarnings("deprecation")
    void configure(OtlpGrpcSpanExporterBuilder exporter, String endpoint) {
        URI uri = URI.create(endpoint);
        String scheme = uri.getScheme();
        int port = uri.getPort();
        if (uri.getHost() == null || (!"https".equals(scheme) && !"http".equals(scheme))) {
            throw new IllegalArgumentException("WORKFLOW_TRACE_SENDER_PEER_INVALID");
        }
        if (port == -1) {
            port = "https".equals(scheme) ? 443 : 80;
        }
        String peer = scheme + "://" + uri.getHost() + ":" + port;
        ManagedChannelBuilder<?> builder = ManagedChannelBuilder.forAddress(uri.getHost(), port)
                .intercept(new AttemptInterceptor());
        if ("http".equals(scheme)) {
            builder.usePlaintext();
        }
        ManagedChannel channel = builder.build();
        exporter.setChannel(channel).setComponentLoader(componentLoader(channel, peer));
    }

    private ComponentLoader componentLoader(ManagedChannel channel, String peer) {
        ComponentLoader loader = ComponentLoader.forClassLoader(WorkflowTraceSenderJournal.class.getClassLoader());
        GrpcSenderProvider delegate = ComponentLoader.loadList(loader, GrpcSenderProvider.class).stream()
                .filter(provider -> provider.getClass().getName().equals(MANAGED_PROVIDER))
                .findFirst().orElseThrow(() -> new IllegalStateException("WORKFLOW_TRACE_MANAGED_SENDER_MISSING"));
        // The OkHttp provider can collapse an invalid gRPC frame into the same empty byte array as a valid message.
        GrpcSenderProvider observed = config -> new RecordingSender(delegate.createSender(config), channel, peer);
        return new ComponentLoader() {
            @Override
            public <T> Iterable<T> load(Class<T> type) {
                return type == GrpcSenderProvider.class ? List.of(type.cast(observed)) : loader.load(type);
            }
        };
    }

    private record Event(int schemaVersion, String runId, String scope, long bankPid, String atUtc, String signal,
            String transport, String sender, String peer, long batch, String event, String requestSha256,
            Integer transportAttempt, Integer code, String responseSha256, Long rejectedSpans, Boolean responseWarning,
            String responseDecodeSource) { }

    private record DecodedResponse(long rejectedSpans, boolean warning) { }

    private synchronized void record(String peer, long batch, String event, String requestSha256, Integer code,
            String responseSha256, DecodedResponse decoded, Integer transportAttempt) {
        if (writeFailed) {
            return;
        }
        try {
            Event row = new Event(1, runId, scope, bankPid, Instant.now().toString(), "traces", "OTLP_GRPC",
                    MANAGED_PROVIDER, peer, batch, event, requestSha256, transportAttempt, code, responseSha256,
                    decoded == null ? null : decoded.rejectedSpans(), decoded == null ? null : decoded.warning(),
                    decoded == null ? null : "MANAGED_GRPC_UNARY_OTLP_TRACE_RESPONSE");
            Files.writeString(path, JSON.writeValueAsString(row) + "\n", StandardOpenOption.APPEND);
        } catch (IOException failure) {
            writeFailed = true;
            LoggerFactory.getLogger(WorkflowTraceSenderJournal.class).warn("WORKFLOW_TRACE_SENDER_JOURNAL_WRITE_FAILED");
        }
    }

    private final class RecordingSender implements GrpcSender {
        private final GrpcSender delegate;
        private final ManagedChannel channel;
        private final String peer;

        private RecordingSender(GrpcSender delegate, ManagedChannel channel, String peer) {
            this.delegate = delegate;
            this.channel = channel;
            this.peer = peer;
        }

        @Override
        public void send(MessageWriter message, Consumer<GrpcResponse> onResponse, Consumer<Throwable> onError) {
            long batch = nextBatch.incrementAndGet();
            record(peer, batch, "SEND", null, null, null, null, null);
            DigestedMessage request = new DigestedMessage(message);
            Attempt attempt = new Attempt();
            Context.current().withValue(ATTEMPT, attempt).run(() -> delegate.send(request, response -> {
                recordResponse(peer, batch, request.sha256(), response, attempt);
                onResponse.accept(response);
            }, error -> {
                record(peer, batch, "TRANSPORT_ERROR", request.sha256(), null, null, null, attempt.lastStream());
                onError.accept(error);
            }));
        }

        @Override
        public CompletableResultCode shutdown() {
            CompletableResultCode result = delegate.shutdown();
            channel.shutdownNow();
            result.whenComplete(() -> record(peer, nextBatch.get(), result.isSuccess() ? "SENDER_CLOSED" : "SENDER_CLOSE_FAILED",
                    null, null, null, null, null));
            return result;
        }
    }

    private void recordResponse(String peer, long batch, String requestSha256, GrpcResponse response, Attempt attempt) {
        int code = response.getStatusCode().getValue();
        if (code != 0) {
            // On non-OK the managed sender supplies a placeholder byte array. There is no validated unary message.
            record(peer, batch, "GRPC_ERROR", requestSha256, code, null, null, attempt.lastStream());
            return;
        }
        byte[] body = response.getResponseMessage();
        String responseSha256 = HexFormat.of().formatHex(sha256().digest(body));
        DecodedResponse decoded;
        try {
            decoded = decodeResponse(CodedInputStream.newInstance(body));
        } catch (IOException invalidResponse) {
            record(peer, batch, "MALFORMED_RESPONSE", requestSha256, code, responseSha256, null, attempt.responseStream);
            return;
        }
        String event = "ACKNOWLEDGED";
        if (requestSha256 == null || attempt.responseStream == null) {
            event = "REQUEST_UNVERIFIED";
        } else if (decoded.rejectedSpans() > 0) {
            event = "PARTIAL_REJECTION";
        }
        record(peer, batch, event, requestSha256, code, responseSha256, decoded, attempt.responseStream);
    }

    private static DecodedResponse decodeResponse(CodedInputStream response) throws IOException {
        DecodedResponse decoded = new DecodedResponse(0, false);
        boolean found = false;
        for (int tag; (tag = response.readTag()) != 0;) {
            if (WireFormat.getTagFieldNumber(tag) != 1) {
                skip(response, tag);
                continue;
            }
            if (found || WireFormat.getTagWireType(tag) != WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                throw new IOException("INVALID_OTLP_PARTIAL_SUCCESS");
            }
            found = true;
            int limit = response.pushLimit(response.readUInt32());
            decoded = decodePartialSuccess(response);
            response.popLimit(limit);
        }
        return decoded;
    }

    private static DecodedResponse decodePartialSuccess(CodedInputStream partial) throws IOException {
        long rejected = 0;
        boolean warning = false;
        boolean found = false;
        boolean foundMessage = false;
        for (int tag; (tag = partial.readTag()) != 0;) {
            int field = WireFormat.getTagFieldNumber(tag);
            if (field == 2) {
                if (foundMessage || WireFormat.getTagWireType(tag) != WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    throw new IOException("INVALID_OTLP_WARNING");
                }
                foundMessage = true;
                warning = !partial.readStringRequireUtf8().isEmpty();
                continue;
            }
            if (field != 1) {
                skip(partial, tag);
                continue;
            }
            if (found || WireFormat.getTagWireType(tag) != WireFormat.WIRETYPE_VARINT) {
                throw new IOException("INVALID_OTLP_REJECT_COUNT");
            }
            found = true;
            rejected = partial.readInt64();
            if (rejected < 0) {
                throw new IOException("NEGATIVE_OTLP_REJECT_COUNT");
            }
        }
        return new DecodedResponse(rejected, warning);
    }

    private static void skip(CodedInputStream input, int tag) throws IOException {
        if (WireFormat.getTagWireType(tag) == WireFormat.WIRETYPE_START_GROUP || !input.skipField(tag)) {
            throw new IOException("INVALID_OTLP_FIELD");
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static final class Attempt {
        private final AtomicInteger streamCount = new AtomicInteger();
        private volatile Integer responseStream;

        private Integer lastStream() {
            int count = streamCount.get();
            return count == 0 ? null : count;
        }
    }

    private static final class AttemptInterceptor implements ClientInterceptor {
        @Override
        public <Q, R> ClientCall<Q, R> interceptCall(MethodDescriptor<Q, R> method, CallOptions options, Channel next) {
            Attempt attempt = ATTEMPT.get();
            if (attempt == null) {
                return next.newCall(method, options);
            }
            return next.newCall(method, options.withStreamTracerFactory(new ClientStreamTracer.Factory() {
                @Override
                public ClientStreamTracer newClientStreamTracer(ClientStreamTracer.StreamInfo info, Metadata headers) {
                    int sequence = attempt.streamCount.incrementAndGet();
                    return new ClientStreamTracer() {
                        @Override
                        public void inboundMessage(int messageSequence) {
                            attempt.responseStream = sequence;
                        }
                    };
                }
            }));
        }
    }

    private static final class DigestedMessage implements MessageWriter {
        private final MessageWriter message;
        private String observedSha256;
        private boolean mismatch;

        private DigestedMessage(MessageWriter message) {
            this.message = message;
        }

        @Override
        public void writeMessage(OutputStream output) throws IOException {
            MessageDigest digest = WorkflowTraceSenderJournal.sha256();
            message.writeMessage(new DigestOutputStream(output, digest));
            String serialized = HexFormat.of().formatHex(digest.digest());
            synchronized (this) {
                mismatch |= observedSha256 != null && !observedSha256.equals(serialized);
                observedSha256 = serialized;
            }
        }

        @Override
        public int getContentLength() {
            return message.getContentLength();
        }

        private synchronized String sha256() {
            return mismatch ? null : observedSha256;
        }
    }
}
