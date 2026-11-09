package com.mobileagent.app.domain;

import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.observability.HandoffKeyword;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ChatServiceHandoffLocaleTest {
    @Test
    void handoffReplyUsesTheFrozenRequestLanguageWithoutCallingAModel() {
        ChatService service = new ChatService(null, null, null, 10);
        for (String locale : new String[] { "en-US", "zh-CN" }) {
            String turn = "handoff-" + locale;
            TurnContext.open("handoff-locale", new TurnContext.Frozen(turn, locale, null));
            try {
                var chunk = service.handle("handoff-locale", "customer service").blockFirst();
                assertThat(chunk).isNotNull();
                assertThat(chunk.getIntent()).isEqualTo("CHAT");
                if (locale.equals("en-US")) {
                    assertThat(chunk.getContent()).contains("human agent", "customer service").doesNotContain("人工");
                } else {
                    assertThat(chunk.getContent()).isEqualTo(HandoffKeyword.HANDSHAKE_REPLY);
                }
            } finally {
                TurnContext.close("handoff-locale", turn);
                AgentSpanContext.clear();
            }
        }
    }
}
