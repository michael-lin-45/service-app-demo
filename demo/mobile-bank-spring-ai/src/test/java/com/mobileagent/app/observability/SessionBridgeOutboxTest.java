package com.mobileagent.app.observability;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mobileagent.app.observability.session.SessionEvent;
import com.mobileagent.app.observability.session.SessionEventType;
import com.mobileagent.app.observability.payload.PayloadAccessRequest;
import com.mobileagent.app.observability.payload.PayloadStore;
import com.mobileagent.app.observability.payload.SensitivePayload;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

class SessionBridgeOutboxTest {

    @Test
    void storesOriginalContentOnlyInPayloadStoreAndPublishesItsOpaqueReference() {
        List<SessionEvent> published = new ArrayList<>();
        AtomicReference<SensitivePayload> stored = new AtomicReference<>();
        PayloadStore payloadStore = new PayloadStore() {
            @Override
            public String store(SensitivePayload payload) {
                stored.set(payload);
                return "opaque-payload-ref";
            }

            @Override
            public SensitivePayload read(String payloadRef, PayloadAccessRequest accessRequest) {
                throw new UnsupportedOperationException();
            }
        };
        SessionBridge bridge = new SessionBridge(published::add, payloadStore);
        String rawInput = "向卡号6222021234567890转账";
        String rawOutput = "手机号13812345678已确认";

        bridge.reportSession(
                "session-1",
                rawInput,
                rawOutput,
                "TRANSFER",
                "L0→L1→L2",
                0.9,
                100,
                20,
                "trace-1",
                "COMPLETED",
                false,
                rawInput);

        assertThat(stored.get().input()).isEqualTo(rawInput);
        assertThat(stored.get().output()).isEqualTo(rawOutput);
        assertThat(stored.get().turnId()).isEqualTo(published.get(0).turnId());
        assertThat(published.get(0).payloadRef()).isEqualTo("opaque-payload-ref");
        assertThat(published.get(0).safeProjection().toString())
                .doesNotContain(rawInput, rawOutput, "6222021234567890", "13812345678");
    }

    @Test
    void projectsUserIdTokenWhenCallerSuppliesAUserId() {
        List<SessionEvent> published = new ArrayList<>();
        SessionBridge bridge = new SessionBridge(published::add);

        bridge.reportSession(
                "session-1",
                "hello",
                "hi",
                "CHAT",
                "L0→L1",
                0.9,
                100,
                20,
                "trace-1",
                "COMPLETED",
                false,
                "hello",
                "ui-user-9");

        assertThat(published.get(0).safeProjection())
                .containsEntry("user_id_token", "ui-user-9")
                .containsEntry("channel", "app");
    }

    @Test
    void preservesClientTurnIdWhenCallerSuppliesOne() {
        List<SessionEvent> published = new ArrayList<>();
        SessionBridge bridge = new SessionBridge(published::add);

        bridge.reportSession(
                "session-1", "hello", "hi", "CHAT", "L0→L1", 0.9, 100, 20,
                "trace-1", "COMPLETED", false, "hello", "ui-user-9", "client-turn-7");

        assertThat(published).singleElement().extracting(SessionEvent::turnId)
                .isEqualTo("client-turn-7");
    }

    @Test
    void publishesAProtectedTurnEventWithoutLoggingOrProjectingRawContent() {
        List<SessionEvent> published = new ArrayList<>();
        SessionBridge bridge = new SessionBridge(published::add);
        Logger logger = (Logger) LoggerFactory.getLogger(SessionBridge.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        String rawInput = "请从卡号 6222021234567890 转账";
        String rawResponse = "已联系手机号 13812345678";
        try {
            bridge.reportSession(
                    " customer-session-1 ",
                    rawInput,
                    rawResponse,
                    "TRANSFER",
                    "L0→L1→L2(TRANSFER)",
                    0.91,
                    320,
                    88,
                    "0123456789abcdef0123456789abcdef",
                    "COMPLETED",
                    false,
                    rawInput);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }

        assertThat(published).hasSize(1);
        SessionEvent event = published.get(0);
        assertThat(event.eventType()).isEqualTo(SessionEventType.TURN_COMPLETED);
        assertThat(event.sessionId()).isEqualTo("customer-session-1");
        assertThat(event.safeProjection().toString())
                .doesNotContain(rawInput)
                .doesNotContain(rawResponse)
                .doesNotContain("6222021234567890")
                .doesNotContain("13812345678")
                .contains("7890")
                .contains("138****5678");
        assertThat(appender.list.stream().map(ILoggingEvent::getFormattedMessage))
                .noneMatch(message -> message.contains(rawInput) || message.contains(rawResponse));
    }
}
