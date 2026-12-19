package com.openjiuwen.example.fastintent;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.HttpSessionEventTransport;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.SessionEventOutbox;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

final class FastIntentReliableEvents implements AutoCloseable {
    private static final String PREFIX = "--openjiuwen.service.otel.session-events.";
    private final SessionEventOutbox outbox;

    private FastIntentReliableEvents(SessionEventOutbox outbox) {
        this.outbox = outbox;
    }

    static FastIntentReliableEvents fromArgs(String[] args) {
        if (!Boolean.parseBoolean(option(args, "enabled"))) {
            return new FastIntentReliableEvents(null);
        }
        String ingestValue = System.getenv("OPENJIUWEN_SERVICE_OTEL_SESSION_EVENTS_TOKEN");
        if (ingestValue == null || ingestValue.isBlank()) {
            throw new IllegalStateException("Fast reliable delivery requires the launcher credential");
        }
        var transport = new HttpSessionEventTransport(
                URI.create(required(args, "endpoint")), ingestValue, Duration.ofSeconds(3));
        return new FastIntentReliableEvents(new SessionEventOutbox(
                Path.of(required(args, "outbox-path")), required(args, "producer"), transport,
                Clock.systemUTC(), Duration.ofSeconds(1), Duration.ofMinutes(1), true, Duration.ofSeconds(1)));
    }

    void completed(String session, long startNanos) {
        if (outbox != null) {
            outbox.publishTerminal(session, UUID.randomUUID().toString(), true,
                    Duration.ofNanos(System.nanoTime() - startNanos).toMillis(), Map.of());
        }
    }

    QueryStreamObserver observeStream(String session, QueryStreamObserver downstream) {
        if (outbox == null) {
            return downstream;
        }
        long started = System.nanoTime();
        return new QueryStreamObserver() {
            private boolean answered;
            private boolean unsuccessful;
            private boolean terminal;

            @Override
            public void onNext(QueryChunk chunk) {
                String type = chunk.getType();
                if (QueryChunk.TYPE_INTERRUPT.equals(type) || QueryChunk.TYPE_ERROR.equals(type)
                        || "cancel".equals(type)) {
                    unsuccessful = true;
                }
                if (QueryChunk.TYPE_CHUNK.equals(type) && chunk.getData() instanceof Map<?, ?> data
                        && "answer".equals(data.get("type"))) {
                    Object payload = data.get("payload");
                    answered |= payload != null && !payload.toString().isBlank();
                }
                downstream.onNext(chunk);
            }

            @Override
            public void onComplete() {
                if (terminal) {
                    return;
                }
                terminal = true;
                if (answered && !unsuccessful && !isCancelled()) {
                    completed(session, started);
                }
                downstream.onComplete();
            }

            @Override
            public void onError(Throwable error) {
                if (!terminal) {
                    terminal = true;
                    downstream.onError(error);
                }
            }

            @Override
            public boolean isCancelled() {
                return downstream.isCancelled() || Thread.currentThread().isInterrupted();
            }
        };
    }

    private static String option(String[] args, String name) {
        String key = PREFIX + name + "=";
        return Arrays.stream(args).filter(arg -> arg.startsWith(key))
                .map(arg -> arg.substring(key.length())).reduce((first, last) -> last).orElse("");
    }

    private static String required(String[] args, String name) {
        String value = option(args, name);
        if (value.isBlank()) throw new IllegalArgumentException("Missing fast delivery option: " + name);
        return value;
    }

    @Override
    public void close() {
        if (outbox != null) outbox.close();
    }
}
