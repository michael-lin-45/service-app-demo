/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.matcher;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agents.intent.exception.IntentMatchException;
import com.openjiuwen.agents.intent.model.ProjectedMessage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Bounded HTTP/SSE client. Each request has its own cancellation handle and total deadline.
 *
 * @since 0.1.1
 */
public final class HttpVersatileIntentWorkflowClient implements VersatileIntentWorkflowClient {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Logger LOG = LoggerFactory.getLogger(HttpVersatileIntentWorkflowClient.class);
    private static final int MAX_RESPONSE_BYTES = 1_048_576;
    private static final String PLACEHOLDER = "{conversation_id}";
    private static final String VALIDATION_ID = "validation-conversation-id";
    private static final AtomicInteger THREAD_IDS = new AtomicInteger();
    private static final ThreadPoolExecutor REQUESTS = new ThreadPoolExecutor(4, 8, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), task -> {
                Thread thread = Executors.defaultThreadFactory().newThread(task);
                thread.setName("versatile-intent-http-" + THREAD_IDS.incrementAndGet());
                thread.setDaemon(true);
                thread.setUncaughtExceptionHandler((worker, error) ->
                        LOG.error("Versatile intent HTTP worker failed type={}", error.getClass().getSimpleName()));
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    private static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = Executors.defaultThreadFactory().newThread(task);
        thread.setName("versatile-intent-deadline");
        thread.setDaemon(true);
        thread.setUncaughtExceptionHandler((worker, error) ->
                LOG.error("Versatile intent deadline worker failed type={}", error.getClass().getSimpleName()));
        return thread;
    });

    static {
        DEADLINES.setRemoveOnCancelPolicy(true);
    }

    private final String endpointTemplate;
    private final URI configuredEndpoint;
    private final int connectMillis;
    private final int readMillis;
    private final long totalMillis;
    private final String authorization;

    public HttpVersatileIntentWorkflowClient(URI endpoint, Duration connectTimeout, Duration readTimeout,
            String authorization) {
        this(endpoint.toString(), connectTimeout, readTimeout, defaultTotalTimeout(connectTimeout, readTimeout),
                authorization);
    }

    public HttpVersatileIntentWorkflowClient(String endpointTemplate, Duration connectTimeout, Duration readTimeout,
            String authorization) {
        this(endpointTemplate, connectTimeout, readTimeout, defaultTotalTimeout(connectTimeout, readTimeout),
                authorization);
    }

    public HttpVersatileIntentWorkflowClient(String endpointTemplate, Duration connectTimeout, Duration readTimeout,
            Duration totalTimeout, String authorization) {
        this.endpointTemplate = Objects.requireNonNull(endpointTemplate, "endpointTemplate");
        configuredEndpoint = validateEndpoint(endpointTemplate);
        connectMillis = Math.toIntExact(Objects.requireNonNull(connectTimeout, "connectTimeout").toMillis());
        readMillis = Math.toIntExact(Objects.requireNonNull(readTimeout, "readTimeout").toMillis());
        totalMillis = Objects.requireNonNull(totalTimeout, "totalTimeout").toMillis();
        if (connectMillis < 1 || readMillis < 1 || totalMillis < 1) {
            throw new IllegalArgumentException("Timeouts must be positive");
        }
        if (authorization != null && (authorization.contains("\r") || authorization.contains("\n"))) {
            throw new IllegalArgumentException("Authorization header is invalid");
        }
        this.authorization = authorization;
    }

    @Override
    public String match(String query, List<ProjectedMessage> messages) {
        return match(java.util.UUID.randomUUID().toString(), query, messages);
    }

    @Override
    public String match(String conversationId, String query, List<ProjectedMessage> messages) {
        return start(conversationId, query, messages).await();
    }

    @Override
    public WorkflowCall start(String conversationId, String query, List<ProjectedMessage> messages) {
        if (conversationId == null || conversationId.isBlank()) {
            throw new IntentMatchException("VERSATILE_CONVERSATION_ID_MISSING");
        }
        String encoded = java.net.URLEncoder.encode(conversationId, StandardCharsets.UTF_8).replace("+", "%20");
        URI endpoint = validateResolvedEndpoint(endpointTemplate.replace(PLACEHOLDER, encoded));
        byte[] request;
        try {
            request = MAPPER.writeValueAsBytes(Map.of("inputs", Map.of("query", query, "messages", messages)));
        } catch (IOException exception) {
            throw new IntentMatchException("VERSATILE_REQUEST_SERIALIZATION_FAILED");
        }
        return new HttpWorkflowCall(endpoint, request);
    }

    private static Duration defaultTotalTimeout(Duration connectTimeout, Duration readTimeout) {
        return Objects.requireNonNull(connectTimeout, "connectTimeout")
                .plus(Objects.requireNonNull(readTimeout, "readTimeout"));
    }

    private static URI validateEndpoint(String template) {
        URI endpoint;
        try {
            endpoint = URI.create(template.replace(PLACEHOLDER, VALIDATION_ID));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Workflow requires a fixed HTTP origin");
        }
        if (!("http".equals(endpoint.getScheme()) || "https".equals(endpoint.getScheme()))
                || endpoint.getHost() == null || endpoint.getRawUserInfo() != null || endpoint.getRawFragment() != null
                || endpoint.getRawAuthority().contains(VALIDATION_ID)) {
            throw new IllegalArgumentException("Workflow requires a fixed HTTP origin");
        }
        return endpoint;
    }

    private URI validateResolvedEndpoint(String value) {
        URI endpoint;
        try {
            endpoint = URI.create(value);
        } catch (IllegalArgumentException exception) {
            throw new IntentMatchException("VERSATILE_HTTP_TARGET_INVALID");
        }
        if (endpoint.getHost() == null || !configuredEndpoint.getScheme().equals(endpoint.getScheme())
                || !configuredEndpoint.getHost().equalsIgnoreCase(endpoint.getHost())
                || configuredEndpoint.getPort() != endpoint.getPort() || endpoint.getRawUserInfo() != null
                || endpoint.getRawFragment() != null) {
            throw new IntentMatchException("VERSATILE_HTTP_TARGET_INVALID");
        }
        return endpoint;
    }

    private String execute(URI endpoint, byte[] request, AtomicReference<HttpURLConnection> active,
            AtomicInteger responseStatus) {
        HttpURLConnection connection = null;
        boolean connecting = true;
        try {
            if (!(endpoint.toURL().openConnection() instanceof HttpURLConnection httpConnection)) {
                throw new IntentMatchException("VERSATILE_HTTP_CONNECTION_INVALID");
            }
            connection = httpConnection;
            active.set(connection);
            if (Thread.currentThread().isInterrupted()) {
                throw new IntentMatchException("VERSATILE_HTTP_CANCELLED");
            }
            connection.setConnectTimeout(connectMillis);
            connection.setReadTimeout(readMillis);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Accept", "text/event-stream");
            if (authorization != null && !authorization.isBlank()) {
                connection.setRequestProperty("Authorization", authorization);
            }
            connection.setFixedLengthStreamingMode(request.length);
            connection.connect();
            connecting = false;
            try (var output = connection.getOutputStream()) {
                output.write(request);
            }
            int status = connection.getResponseCode();
            responseStatus.set(status);
            if (status < 200 || status >= 300) {
                throw new IntentMatchException("VERSATILE_HTTP_STATUS");
            }
            try (var input = connection.getInputStream()) {
                byte[] body = input.readNBytes(MAX_RESPONSE_BYTES + 1);
                if (body.length > MAX_RESPONSE_BYTES) {
                    throw new IntentMatchException("VERSATILE_RESPONSE_TOO_LARGE");
                }
                return new String(body, StandardCharsets.UTF_8);
            }
        } catch (SocketTimeoutException exception) {
            throw new IntentMatchException(connecting ? "VERSATILE_HTTP_CONNECT_TIMEOUT"
                    : "VERSATILE_HTTP_READ_TIMEOUT");
        } catch (IOException exception) {
            // Provider exception text may contain a credential-bearing URL or response.
            throw new IntentMatchException("VERSATILE_HTTP_IO_" + exception.getClass().getSimpleName());
        } finally {
            active.set(null);
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private final class HttpWorkflowCall implements WorkflowCall {
        private final AtomicReference<HttpURLConnection> active = new AtomicReference<>();
        private final AtomicReference<String> stopCode = new AtomicReference<>();
        private final AtomicInteger responseStatus = new AtomicInteger();
        private final Future<String> result;
        private final ScheduledFuture<?> deadline;
        private final long startedNanos = System.nanoTime();

        private HttpWorkflowCall(URI endpoint, byte[] request) {
            try {
                result = REQUESTS.submit(() -> execute(endpoint, request, active, responseStatus));
            } catch (java.util.concurrent.RejectedExecutionException exception) {
                throw new IntentMatchException("VERSATILE_HTTP_BUSY");
            }
            deadline = DEADLINES.schedule(() -> stop("VERSATILE_HTTP_TOTAL_TIMEOUT"), totalMillis,
                    TimeUnit.MILLISECONDS);
        }

        @Override
        public String await() {
            try {
                String response = result.get();
                if (stopCode.get() != null) {
                    throw new IntentMatchException(stopCode.get());
                }
                LOG.info("Versatile intent workflow completed workflow=intent status={} elapsedNanos={}",
                        responseStatus.get(), System.nanoTime() - startedNanos);
                return response;
            } catch (InterruptedException exception) {
                cancel();
                throw failure("VERSATILE_HTTP_CANCELLED");
            } catch (CancellationException exception) {
                throw failure(stopCode.get() == null ? "VERSATILE_HTTP_CANCELLED" : stopCode.get());
            } catch (ExecutionException exception) {
                Throwable cause = exception.getCause();
                String code = cause instanceof IntentMatchException ? cause.getMessage()
                        : "VERSATILE_HTTP_FAILURE_" + cause.getClass().getSimpleName();
                throw failure(stopCode.get() == null ? code : stopCode.get());
            } finally {
                deadline.cancel(false);
            }
        }

        @Override
        public void cancel() {
            stop("VERSATILE_HTTP_CANCELLED");
        }

        private void stop(String code) {
            if (result.isDone() || !stopCode.compareAndSet(null, code)) {
                return;
            }
            result.cancel(true);
            HttpURLConnection connection = active.get();
            if (connection != null) {
                connection.disconnect();
            }
        }

        private IntentMatchException failure(String code) {
            LOG.info("Versatile intent workflow failed workflow=intent status={} code={} elapsedNanos={}",
                    responseStatus.get(), code, System.nanoTime() - startedNanos);
            return new IntentMatchException(code);
        }
    }
}
