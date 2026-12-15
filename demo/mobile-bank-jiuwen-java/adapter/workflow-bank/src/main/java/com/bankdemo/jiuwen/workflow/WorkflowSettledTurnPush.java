package com.bankdemo.jiuwen.workflow;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobilebank.cohort.NativeTurnRoster;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

/**
 * Settled-Turn Push（WP-6，OpenJiuwen 栈）。
 *
 * <p>轮次到达技术终态时，本组件把 {@code (admitted_at, technical_outcome, inference_status)}
 * 一次性推到平台。平台按 {@code admitted_at} 归桶即可算出 RUN-016 / AGT-002，因此不再需要
 * 反向拉取进程内存的 {@code BANK_NATIVE_TURN_READ_TOKEN}：重启不丢历史、多实例可汇总、
 * 任何窗口都能查。</p>
 *
 * <p>平台以 {@code (systemKey, producer, turnId)} 作为确定性幂等键，重放不会双计。</p>
 */
@Component
public class WorkflowSettledTurnPush {

    private static final Logger LOG = LoggerFactory.getLogger(WorkflowSettledTurnPush.class);

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private final NativeTurnRoster roster;
    private final String businessEventsUrl;
    private final String token;

    @Autowired
    public WorkflowSettledTurnPush(NativeTurnRoster roster,
            @Value("${workflow.bank.platform-base-url:}") String platformBaseUrl,
            @Value("${workflow.bank.ingest-token:}") String ingestToken) {
        this.roster = roster;
        String base = platformBaseUrl == null || platformBaseUrl.isBlank()
                ? "http://127.0.0.1:9090" : platformBaseUrl;
        this.businessEventsUrl = base.replaceAll("/+$", "") + "/api/v1/business-events";
        this.token = ingestToken == null ? "" : ingestToken;
    }

    @PostConstruct
    void bind() {
        if (roster != null) {
            roster.onSettled(this::push);
        }
    }

    private void push(NativeTurnRoster.Settled settled) {
        if (settled == null || settled.run() == null || token.isBlank()
                || settled.sourceSessionId() == null || settled.run().acceptedRunId() == null
                || settled.admittedAt() == null || settled.inference() == null) {
            return;
        }
        String result = switch (settled.outcome()) {
            case SUCCESS -> "completed";
            case CANCELLED -> "cancelled";
            case FAILURE -> "error";
        };
        var event = new LinkedHashMap<String, Object>();
        event.put("event_type", "mbank_turn_outcome");
        event.put("event_id", "settled-" + UUID.nameUUIDFromBytes((settled.run().system() + "\0"
                + settled.run().producer() + "\0" + settled.run().acceptedRunId())
                .getBytes(StandardCharsets.UTF_8)));
        event.put("system_key", settled.run().system());
        event.put("producer", settled.run().producer());
        event.put("session_id", settled.sourceSessionId());
        event.put("turn_id", settled.run().acceptedRunId());
        event.put("result", result);
        if ("error".equals(result)) {
            event.put("outcome_reason", "UPSTREAM_ERROR");
        }
        event.put("admitted_at", settled.admittedAt().toString());
        event.put("technical_outcome", settled.outcome().name());
        event.put("inference_status", settled.inference().name());
        event.put("channel", "app");
        event.put("source", "settled-turn-push");
        event.put("ts", settled.settledAt() == null ? Instant.now().toString() : settled.settledAt().toString());
        try {
            var request = HttpRequest.newBuilder(URI.create(businessEventsUrl))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token)
                    .POST(HttpRequest.BodyPublishers.ofString(
                            json.writeValueAsString(event), StandardCharsets.UTF_8))
                    .build();
            try (Scope ignored = Context.root().makeCurrent()) {
                http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                        .thenAccept(response -> {
                            if (response.statusCode() != 200) {
                                LOG.debug("Settled turn rejected by platform, HTTP {}", response.statusCode());
                            }
                        })
                        .exceptionally(failure -> {
                            LOG.debug("Settled turn delivery failed: {}", failure.getClass().getSimpleName());
                            return null;
                        });
            }
        } catch (Exception invalid) {
            LOG.debug("Settled turn could not be prepared: {}", invalid.getClass().getSimpleName());
        }
    }

    /** Kept for callers that need the payload shape without going through the network. */
    Map<String, Object> payload(NativeTurnRoster.Settled settled) {
        var event = new LinkedHashMap<String, Object>();
        event.put("admitted_at", settled.admittedAt().toString());
        event.put("technical_outcome", settled.outcome().name());
        event.put("inference_status", settled.inference() == null ? null : settled.inference().name());
        return event;
    }
}
