package com.mobileagent.app.controller;

import com.mobileagent.app.observability.AnswerPresentedPublisher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * 统一受信任 BFF 埋点代理（WP-1，Spring AI 栈）。
 *
 * <p>手机银行前端不再直连平台匿名入口（该入口已加固为 202 隔离，继续直连就是断流）。
 * 浏览器交互事件一律经本入口：校验会话与用户上下文 → 强制覆写 {@code systemKey} /
 * {@code producer} / {@code source} → 走机机受信任通道送到平台 {@code POST /api/v1/business-events}。</p>
 *
 * <p><b>三类服务端权威事件绝不接受浏览器上报</b>（{@code mbank_question_submit} /
 * {@code mbank_answer_presented} / {@code mbank_turn_outcome}）：它们由对话引擎自己持
 * {@code INGEST_TOKEN} 推送。浏览器若能经 BFF 伪造它们，就等于伪造了推理与轮次终态账本。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/bank")
public class BankTrackController {

    /** 13 类浏览器交互事件 + 客户端中断；与平台 trust 校验的浏览器集合一致。 */
    private static final Set<String> BROWSER_EVENTS = Set.of(
            "mbank_page_view", "mbank_session_start", "mbank_session_complete",
            "mbank_online_heartbeat", "mbank_turn_client_timing",
            "mbank_suggestion_impression", "mbank_suggestion_click",
            "mbank_card_click", "mbank_human_click",
            "mbank_result_card_impression", "mbank_result_card_click",
            "mbank_business_flow_started", "mbank_business_flow_completed",
            "mbank_session_interrupted");

    /** Server-authority events: only the dialog engine's own machine channel may push them. */
    private static final Set<String> SERVER_EVENTS = Set.of(
            "mbank_question_submit", "mbank_answer_presented", "mbank_turn_outcome");

    private static final Set<String> PLACEHOLDER_USERS = Set.of("unknown", "未采集");
    private static final Set<String> PAGES = Set.of("home", "account", "wealth", "transfer", "chat");
    private static final int MAX_FIELD = 128;

    private final AnswerPresentedPublisher publisher;

    public BankTrackController(AnswerPresentedPublisher publisher) {
        this.publisher = publisher;
    }

    @PostMapping(value = "/track", consumes = MediaType.APPLICATION_JSON_VALUE)
    public CompletableFuture<ResponseEntity<Void>> track(@RequestBody Map<String, Object> body) {
        String eventType = text(body.get("eventType"), body.get("event_type"));
        if (eventType == null) {
            return reject(400);
        }
        if (SERVER_EVENTS.contains(eventType)) {
            // BFF-BE-04：浏览器不得伪造服务端推理/轮次终态。
            log.debug("BFF rejected server-authority event {}", eventType);
            return reject(403);
        }
        if (!BROWSER_EVENTS.contains(eventType)) {
            return reject(400);
        }
        String sessionId = text(body.get("sessionId"), body.get("session_id"));
        if (sessionId == null || sessionId.length() > MAX_FIELD) {
            return reject(401);
        }
        String userId = text(body.get("userId"), body.get("user_id"));
        if (userId != null && PLACEHOLDER_USERS.contains(userId.toLowerCase(Locale.ROOT))) {
            // WP-7: a display placeholder is not an identity — treat it as anonymous and refuse.
            userId = null;
        }
        if (userId == null) {
            return reject(401);
        }
        if (userId.length() > 64) {
            return reject(400);
        }
        if ("mbank_page_view".equals(eventType)) {
            String page = text(body.get("page"));
            if (page == null || !PAGES.contains(page)) {
                return reject(400);
            }
        }
        if (!bounded(body)) {
            return reject(400);
        }
        var payload = new LinkedHashMap<String, Object>(body);
        payload.put("eventType", eventType);
        payload.put("sessionId", sessionId);
        payload.put("ts", java.time.Instant.now().toString());
        return publisher.forwardTrustedBrowserEvent(payload, userId)
                .thenApply(accepted -> accepted
                        ? ResponseEntity.noContent().build()
                        : ResponseEntity.status(503).build());
    }

    private static boolean bounded(Map<String, Object> body) {
        for (Map.Entry<String, Object> entry : body.entrySet()) {
            if (entry.getValue() instanceof String text && text.length() > 256) {
                return false;
            }
        }
        return true;
    }

    private static CompletableFuture<ResponseEntity<Void>> reject(int status) {
        return CompletableFuture.completedFuture(ResponseEntity.status(status).build());
    }

    private static String text(Object... candidates) {
        for (Object candidate : candidates) {
            if (candidate instanceof String value && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }
}
