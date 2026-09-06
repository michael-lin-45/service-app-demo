package com.mobileagent.app.util;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;

import static org.assertj.core.api.Assertions.assertThat;

class ChatPromptComposerTest {

    @Test
    void composePutsSystemThenHistoryThenUser() {
        List<Message> history = List.of(new UserMessage("昨天聊过"), new UserMessage("好的"));
        List<Message> all = ChatPromptComposer.compose(
                "你是一个专业的手机银行助手。", history, "今天天气不错");

        assertThat(all.get(0).getMessageType()).isEqualTo(MessageType.SYSTEM);
        assertThat(all.get(0).getText()).contains("手机银行助手");
        assertThat(all.get(all.size() - 1).getMessageType()).isEqualTo(MessageType.USER);
        assertThat(all.get(all.size() - 1).getText()).isEqualTo("今天天气不错");
        assertThat(all).hasSize(4);
        assertThat(all.get(0)).isInstanceOf(SystemMessage.class);
    }

    @Test
    void composeSkipsBlankSystemAndNullHistory() {
        List<Message> all = ChatPromptComposer.compose("  ", null, "hi");
        assertThat(all).hasSize(1);
        assertThat(all.get(0).getMessageType()).isEqualTo(MessageType.USER);
    }
}
