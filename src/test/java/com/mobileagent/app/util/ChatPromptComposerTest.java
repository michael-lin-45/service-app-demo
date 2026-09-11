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

    @Test
    void composeDropsTrailingHistoryUserEqualToCurrentInput() {
        List<Message> history = List.of(
                new UserMessage("看看有什么理财产品"),
                new org.springframework.ai.chat.messages.AssistantMessage("这是推荐"),
                new UserMessage("我的理财收益怎么样"),
                new UserMessage("我的理财收益怎么样"));
        List<Message> all = ChatPromptComposer.compose("规则", history, "我的理财收益怎么样");

        assertThat(all).hasSize(4);
        assertThat(all.get(0).getMessageType()).isEqualTo(MessageType.SYSTEM);
        assertThat(all.get(1).getText()).isEqualTo("看看有什么理财产品");
        assertThat(all.get(2).getMessageType()).isEqualTo(MessageType.ASSISTANT);
        assertThat(all.get(3).getText()).isEqualTo("我的理财收益怎么样");
        assertThat(all.stream().filter(m -> m.getMessageType() == MessageType.USER)).hasSize(2);
    }

    @Test
    void composeFirstTurnHistoryOnlyCurrentUserHasNoDuplicate() {
        List<Message> history = List.of(new UserMessage("看看有什么理财产品"));
        List<Message> all = ChatPromptComposer.compose("规则", history, "看看有什么理财产品");

        assertThat(all).hasSize(2);
        assertThat(all.get(0).getMessageType()).isEqualTo(MessageType.SYSTEM);
        assertThat(all.get(1).getText()).isEqualTo("看看有什么理财产品");
    }

    @Test
    void fromTemplateWithUserPutsUtteranceOnUserNotSystem() {
        String full = """
                你是手机银行智能助手。判断用户是否想取消/放弃当前操作。

                当前场景: 正在解读理财产品
                用户输入: 对比一下稳利宝

                判断标准:
                - 取消: 用户明确表达不想继续
                """;
        var prompt = ChatPromptComposer.fromTemplateWithUser(full, "对比一下稳利宝");
        assertThat(prompt.getInstructions()).anyMatch(m ->
                m.getMessageType() == MessageType.SYSTEM
                        && m.getText().contains("判断用户是否想取消")
                        && !m.getText().contains("对比一下稳利宝"));
        assertThat(prompt.getInstructions()).anyMatch(m ->
                m.getMessageType() == MessageType.USER && "对比一下稳利宝".equals(m.getText()));
    }
}
