package com.bankdemo.jiuwen.workflow;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 统一受信任 BFF 埋点代理（WP-1，OpenJiuwen 栈）。
 *
 * <p>与 Spring AI 栈同一套策略：校验会话与用户上下文 → 强制覆写 {@code systemKey} /
 * {@code producer} / {@code source="bff"} → 走机机通道送平台。三类服务端权威事件
 * （提问受理 / 回答呈现 / 轮次终态）一律拒收：它们只能由对话引擎自己持 {@code INGEST_TOKEN} 推送。</p>
 */
@RestController
@RequestMapping("/api/bank")
public class WorkflowBankTrackController {

    private static final Logger LOG = LoggerFactory.getLogger(WorkflowBankTrackController.class);

    private static final Set<String> BROWSER_EVENTS = Set.of(
            "mbank_page_view", "mbank_session_start", "mbank_session_complete",
            "mbank_online_heartbeat", "mbank_turn_client_timing",
            "mbank_suggestion_impression", "mbank_suggestion_click",
            "mbank_card_click", "mbank_human_click",
            "mbank_result_card_impression", "mbank_result_card_click",
            "mbank_business_flow_started", "mbank_business_flow_completed",
            "mbank_session_interrupted");
    private static final Set<String> SERVER_EVENTS = Set.of(
            "mbank_question_submit", "mbank_answer_presented", "mbank_turn_outcome");
    private static final Set<String> PLACEHOLDER_USERS = Set.of("unknown", "未采集");
    private static final Set<String> PAGES = Set.of("home", "account", "wealth", "transfer", "chat");

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private final String businessEventsUrl;
    private final String token;

    public WorkflowBankTrackController(
            @Value("${workflow.bank.platform-base-url:}") String platformBaseUrl,
            @Value("${workflow.bank.ingest-token:}") String ingestToken) {
        String base = platformBaseUrl == null || platformBaseUrl.isBlank()
                ? "http://127.0.0.1:9090" : platformBaseUrl;
        this.businessEventsUrl = base.replaceAll("/+$", "") + "/api/v1/business-events";
        this.token = ingestToken == null ? "" : ingestToken;
    }

    @PostMapping(value = "/track", consumes = MediaType.APPLICATION_JSON_VALUE)
    public CompletableFuture<ResponseEntity<Void>> track(@RequestBody Map<String, Object> body) {
        String eventType = text(body.get("eventType"), body.get("event_type"));
        if (eventType == null) return reject(400);
        if (SERVER_EVENTS.contains(eventType)) return reject(403);
        if (!BROWSER_EVENTS.contains(eventType)) return reject(400);
        String sessionId = text(body.get("sessionId"), body.get("session_id"));
        if (sessionId == null || sessionId.length() > 128) return reject(401);
        String userId = text(body.get("userId"), body.get("user_id"));
        if (userId != null && PLACEHOLDER_USERS.contains(userId.toLowerCase(Locale.ROOT))) {
            userId = null;
        }
        if (userId == null || userId.length() > 64) return reject(401);
        if ("mbank_page_view".equals(eventType)) {
            String page = text(body.get("page"));
            if (page == null || !PAGES.contains(page)) return reject(400);
        }
        var event = new LinkedHashMap<String, Object>(body);
        event.remove("systemKey");
        event.remove("system_key");
        event.remove("producer");
        event.put("event_type", eventType);
        event.put("event_id", event.getOrDefault("event_id",
                event.getOrDefault("eventId", "bff-" + UUID.randomUUID())));
        event.put("system_key", WorkflowBankApplication.SYSTEM_KEY);
        event.put("producer", WorkflowBankApplication.PRODUCER);
        event.put("source", "bff");
        event.put("session_id", sessionId);
        event.put("user_id", userId);
        event.put("ts", Instant.now().toString());
        return send(event);
    }

    private CompletableFuture<ResponseEntity<Void>> send(Map<String, Object> event) {
        if (token.isBlank() || businessEventsUrl.isBlank()) {
            return CompletableFuture.completedFuture(ResponseEntity.status(503).build());
        }
        try {
            var request = HttpRequest.newBuilder(URI.create(businessEventsUrl))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token)
                    .POST(HttpRequest.BodyPublishers.ofString(
                            json.writeValueAsString(event), StandardCharsets.UTF_8))
                    .build();
            CompletableFuture<ResponseEntity<Void>> delivered =
                    http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                            .thenApply(response -> accepted(response)
                                    ? ResponseEntity.<Void>ok().build()
                                    : ResponseEntity.<Void>status(503).build());
            return delivered.exceptionally(failure -> {
                LOG.debug("BFF business event delivery failed: {}",
                        failure.getClass().getSimpleName());
                return ResponseEntity.<Void>status(503).build();
            });
        } catch (Exception invalid) {
            return CompletableFuture.completedFuture(ResponseEntity.status(400).build());
        }
    }

    private boolean accepted(HttpResponse<String> response) {
        if (response.statusCode() != 200) return false;
        try {
            return json.readTree(response.body()).path("code").asInt(-1) == 0;
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return false;
        }
    }

    private static CompletableFuture<ResponseEntity<Void>> reject(int status) {
        return CompletableFuture.completedFuture(ResponseEntity.status(status).build());
    }

    private static String text(Object... candidates) {
        for (Object candidate : candidates) {
            if (candidate instanceof String value && !value.isBlank()) return value.trim();
        }
        return null;
    }
}
