package com.mobileagent.app.workflow;

import java.util.Map;

import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExtractPromptSplitTest {

    @Test
    void callExtractModelSendsSystemAndUserMessages() {
        ChatModel chatModel = mock(ChatModel.class);
        ChatResponse response = mock(ChatResponse.class);
        Generation generation = mock(Generation.class);
        when(chatModel.call(any(Prompt.class))).thenReturn(response);
        when(response.getResult()).thenReturn(generation);
        when(generation.getOutput()).thenReturn(new AssistantMessage("{\"receiver\":\"张三\"}"));

        StubConfig config = new StubConfig(chatModel);
        config.extract("我要给张三转100");

        ArgumentCaptor<Prompt> cap = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(cap.capture());
        Prompt prompt = cap.getValue();
        assertThat(prompt.getInstructions()).anyMatch(m -> m.getMessageType() == MessageType.SYSTEM);
        assertThat(prompt.getInstructions()).anyMatch(m ->
                m.getMessageType() == MessageType.USER && "我要给张三转100".equals(m.getText()));
        assertThat(prompt.getInstructions().stream()
                .filter(m -> m.getMessageType() == MessageType.SYSTEM)
                .findFirst().orElseThrow().getText())
                .contains("提取规则")
                .doesNotContain("我要给张三转100");
    }

    static final class StubConfig extends AbstractGraphConfig {
        StubConfig(ChatModel chatModel) {
            super(chatModel, new ObjectMapper(), null, null);
        }

        Map<String, Object> extract(String input) {
            return callExtractModel(input);
        }

        @Override
        protected String getGraphName() {
            return "stub";
        }

        @Override
        protected String buildExtractPrompt(String userInput) {
            return "你是一个银行转账参数提取器。\n\n用户输入: " + userInput + "\n\n提取规则:\n- receiver: 收款方";
        }

        @Override
        protected Map<String, Object> parseExtractResult(String content) {
            return Map.of();
        }

        @Override
        protected void registerCustomKeys(Map<String, KeyStrategy> strategies) {
        }

        @Override
        protected String getCancelDetectionContext() {
            return "test";
        }
    }
}
