package com.mobileagent.app.controller;

import com.mobileagent.app.observability.AnswerPresentedPublisher;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * BFF-BE-02 / BFF-BE-04 的银行侧策略（Spring AI 栈）。
 *
 * <p>判据是"浏览器能不能把自己的交互升格成服务端权威事实"：不能。
 * 另外占位符 {@code userId}（{@code unknown} / {@code 未采集}）按未登录处理，绝不写进库里。</p>
 */
class BankTrackControllerTest {

    private final AnswerPresentedPublisher publisher = mock(AnswerPresentedPublisher.class);
    private final BankTrackController controller = new BankTrackController(publisher);

    @Test
    void refusesServerAuthorityEventsFromTheBrowser() {
        for (String eventType : new String[]{
                "mbank_question_submit", "mbank_answer_presented", "mbank_turn_outcome"}) {
            var response = controller.track(body(eventType, "user_042")).join();
            assertThat(response.getStatusCode().value()).as(eventType).isEqualTo(403);
        }
        verify(publisher, never()).forwardTrustedBrowserEvent(any(), anyString());
    }

    @Test
    void requiresARealUserContextAndRejectsPlaceholders() {
        assertThat(controller.track(body("mbank_page_view", null)).join().getStatusCode().value())
                .isEqualTo(401);
        assertThat(controller.track(body("mbank_page_view", "unknown")).join().getStatusCode().value())
                .isEqualTo(401);
        assertThat(controller.track(body("mbank_page_view", "未采集")).join().getStatusCode().value())
                .isEqualTo(401);
        Map<String, Object> anonymousSession = body("mbank_page_view", "user_042");
        anonymousSession.remove("sessionId");
        assertThat(controller.track(anonymousSession).join().getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void rejectsUnknownEventsAndUnknownPages() {
        assertThat(controller.track(body("mbank_unknown_event", "user_042")).join().getStatusCode().value())
                .isEqualTo(400);
        Map<String, Object> vault = body("mbank_page_view", "user_042");
        vault.put("page", "vault");
        assertThat(controller.track(vault).join().getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void forwardsABrowserInteractionThroughTheTrustedChannel() {
        when(publisher.forwardTrustedBrowserEvent(any(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(true));

        var response = controller.track(body("mbank_suggestion_click", "user_042")).join();

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(publisher).forwardTrustedBrowserEvent(any(), org.mockito.ArgumentMatchers.eq("user_042"));
    }

    @Test
    void reportsUpstreamFailureWithoutClaimingAcceptance() {
        when(publisher.forwardTrustedBrowserEvent(any(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(false));

        assertThat(controller.track(body("mbank_session_start", "user_042")).join().getStatusCode().value())
                .isEqualTo(503);
    }

    private static Map<String, Object> body(String eventType, String userId) {
        Map<String, Object> body = new HashMap<>();
        body.put("eventType", eventType);
        body.put("sessionId", "session-1");
        body.put("page", "home");
        if (userId != null) {
            body.put("userId", userId);
        }
        return body;
    }
}
