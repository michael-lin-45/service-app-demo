package com.mobileagent.app.observability.session;

import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

/**
 * 20260827: 由 JDK HttpClient 改为 HttpURLConnection 实现。
 * 背景: 本机安全过滤层会对部分 java 进程的环回连接做静默丢包,
 * JDK HttpClient.send() 在此环境下出现远超 requestTimeout 的无限阻塞
 * (outbox 29 条卡 SENDING)。HttpURLConnection 显式设置 connect/read
 * 超时, 保证任何网络异常都在有限时间内暴露并进入重试/DEAD 通道。
 */
@Slf4j
public class HttpSessionEventTransport implements SessionEventTransport {

    private static final String INGEST_PATH = "/api/v1/sessions/events";

    private final String ingestUrl;
    private final ObjectMapper objectMapper;
    private final Duration requestTimeout;
    private final String ingestToken;

    public HttpSessionEventTransport(
            String baseUrl,
            ObjectMapper objectMapper,
            Duration requestTimeout) {
        this(baseUrl, objectMapper, requestTimeout, null);
    }

    public HttpSessionEventTransport(
            String baseUrl,
            ObjectMapper objectMapper,
            Duration requestTimeout,
            String ingestToken) {
        String normalized = baseUrl == null ? "" : baseUrl.trim();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isBlank()) {
            throw new IllegalArgumentException("Session event backend URL must not be blank");
        }
        this.ingestUrl = normalized + INGEST_PATH;
        this.objectMapper = objectMapper;
        this.requestTimeout = requestTimeout == null ? Duration.ofSeconds(5) : requestTimeout;
        String normalizedToken = ingestToken == null ? null : ingestToken.trim();
        if (normalizedToken != null && (normalizedToken.indexOf('\r') >= 0 || normalizedToken.indexOf('\n') >= 0)) {
            throw new IllegalArgumentException("Session event ingest token must be a single HTTP header value");
        }
        this.ingestToken = normalizedToken == null || normalizedToken.isBlank() ? null : normalizedToken;
    }

    @Override
    public DeliveryResult send(SessionEvent event) throws Exception {
        String body = objectMapper.writeValueAsString(event);
        long startMs = System.currentTimeMillis();
        HttpURLConnection conn = (HttpURLConnection) new URL(ingestUrl).openConnection();
        conn.setRequestMethod("POST");
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout((int) Math.min(Integer.MAX_VALUE, requestTimeout.toMillis()));
        conn.setReadTimeout((int) Math.min(Integer.MAX_VALUE, requestTimeout.toMillis()));
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setRequestProperty("Idempotency-Key", event.producer() + ":" + event.eventId());
        if (ingestToken != null) {
            conn.setRequestProperty("Authorization", "Bearer " + ingestToken);
        }
        conn.setUseCaches(false);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(bytes.length);
        try {
            conn.getOutputStream().write(bytes);
            conn.getOutputStream().flush();
        } finally {
            conn.getOutputStream().close();
        }
        int statusCode = conn.getResponseCode();
        // 消费并关闭错误流, 防止连接泄漏
        try {
            if (statusCode >= 400) {
                conn.getErrorStream();
            }
        } finally {
            conn.disconnect();
        }
        log.debug("Session event posted: eventId={}, status={}, costMs={}",
                event.eventId(), statusCode, System.currentTimeMillis() - startMs);
        return classify(statusCode);
    }

    private static DeliveryResult classify(int statusCode) {
        if (statusCode >= 200 && statusCode < 300) {
            return DeliveryResult.success(statusCode, "SESSION_EVENT_ACCEPTED");
        }
        if (statusCode == 422) {
            return DeliveryResult.success(statusCode, "SESSION_EVENT_QUARANTINED");
        }
        if (statusCode == 429 || statusCode >= 500) {
            return DeliveryResult.transientFailure(statusCode, "SESSION_EVENT_RETRYABLE");
        }
        return DeliveryResult.permanentFailure(statusCode, "SESSION_EVENT_REJECTED");
    }
}
